/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.functions.compiledScalarComparison
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.compiledSetSlot
import com.kotlinorm.orm.delete.delete
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.update.update
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.PostgresTestBase
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import java.sql.Types
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.reflect.typeOf

class MutationBindingTest : PostgresTestBase() {
    private val postgres = SamplePostgresJdbcWrapper()

    /**
     * Physical range deletion keeps both bounds when the table is routed at runtime.
     * The original DELETE event type must also survive a logical delete rendered as UPDATE.
     */
    @Test
    fun routedRangeDeletePreservesBindingAndOperationType() {
        val row = TestUser().apply { __tableName = "tb_user_tenant" }
        val range = row.where { it.id >= 10001 && it.id < 10101 }
        val physical = range.delete().logic(false).cascade(false).build(postgres).atomicTasks.single()
        assertEquals(
            """DELETE FROM "tb_user_tenant" WHERE "tb_user_tenant"."id" >= :idMin AND "tb_user_tenant"."id" < :idMax""",
            physical.sql
        )
        assertEquals(mapOf("idMin" to 10001, "idMax" to 10101), physical.paramMap)

        // Reusing a filter must not reuse the previous clause's logical delete override.
        val logical = range.delete().cascade(false).build(postgres).atomicTasks.single()
        assertTrue(logical.statement is SqlDmlStatement.Update)
        assertEquals(KOperationType.DELETE, logical.operationType)
        assertEquals(10001, logical.paramMap["idMin"])
        assertEquals(10101, logical.paramMap["idMax"])
    }

    /**
     * Two updates use the same range but different values. A nullable assignment
     * must receive its own JDBC hint without affecting the later non-null task.
     */
    @Test
    fun rangeUpdateKeepsNullHintsLocalToEachTask() {
        val range = TestUser().where { it.id >= 10001 && it.id < 10101 }
        val cleared = range.update { it.username = null }.cascade(false).build(postgres).atomicTasks.single()
        val changed = range.update { it.username = "changed" }.cascade(false).build(postgres).atomicTasks.single()
        assertEquals(Types.VARCHAR, JdbcParameterTypeHints.from(cleared.stash)["usernameNew"])
        assertTrue("usernameNew" !in JdbcParameterTypeHints.from(changed.stash))

        // Both statements still apply the ordinary update and soft-delete policies.
        for (task in listOf(cleared, changed)) {
            assertEquals(KOperationType.UPDATE, task.operationType)
            assertEquals(10001, task.paramMap["idMin"])
            assertEquals(10101, task.paramMap["idMax"])
            assertTrue(task.paramMap["updateTimeNew"] != null)
            assertTrue(task.sql.contains("\"deleted\" = FALSE"))
        }
        assertEquals(null, cleared.paramMap.getValue("usernameNew"))
        assertEquals("changed", changed.paramMap.getValue("usernameNew"))
    }

    /** Explicit parameter fields override entity aliases only for the captured operation. */
    @Test
    fun parameterSnapshotsKeepOriginalOrderAndOverrides() {
        val context = TestUser().update().context
        val id = context.fieldMap.getValue("id")
        val name = context.fieldMap.getValue("username")
        context.bind("id", "first", name, ParameterSource.Assignment)
        context.bind("idMax", 8, id, ParameterSource.Condition)
        val fields = context.parameterFields()
        val values = context.parameterValues()

        // A patch must not mutate either snapshot or lose the unmodified entity aliases.
        context.bind("id", 3, id, ParameterSource.Patch)
        assertSame(name, fields["id"])
        assertSame(id, fields["idMax"])
        assertSame(name, fields["username"])
        assertEquals(listOf("id", "idMax"), values.keys.toList())
        assertEquals("first", values["id"])
        assertEquals(mapOf("id" to 3), context.parameterValues(ParameterSource.Patch))
    }

    /**
     * A FIR slot captured inside an update predicate must survive OrmContext's fresh
     * condition scope and reach the ordinary Core renderer. Different clause instances
     * bind distinct values even though they use the same compiled call-site identity.
     */
    @Test
    fun compiledScalarUpdatePredicateBindsEachExecutionValue() {
        // Entity.update { ... } selects columns. Record the assignment through the SET receiver.
        fun updateWith(id: Int) = TestUser().update().set { it.username = "updated" }.cascade(false).also { clause ->
            clause.context.captureCondition { row ->
                val predicate = compiledScalarComparison(
                    this,
                    "mutation_update_site_1",
                    0x0001_0001L,
                    SqlBinaryOperator.Equal,
                    row,
                    "id",
                    id,
                    typeOf<Int>(),
                    null
                )
                addCondition(predicate)
                true
            }
        }.build(postgres).atomicTasks.single()

        val first = updateWith(31)
        val second = updateWith(47)
        assertEquals("updated", first.paramMap["usernameNew"])
        assertEquals("updated", second.paramMap["usernameNew"])
        assertEquals(31, first.paramMap["__kronos_bound_22_mutation_update_site_1_0_0"])
        assertEquals(47, second.paramMap["__kronos_bound_22_mutation_update_site_1_0_0"])
        assertTrue(first.statement is SqlDmlStatement.Update)
    }

    /** Physical DELETE uses the same slot pipeline and cached statement renderer. */
    @Test
    fun compiledScalarDeletePredicateBindsExecutionValue() {
        val clause = TestUser().delete().logic(false).cascade(false)
        clause.context.captureCondition { row ->
            addCondition(
                compiledScalarComparison(
                    this,
                    "mutation_delete_site_1",
                    0x0001_0001L,
                    SqlBinaryOperator.Equal,
                    row,
                    "id",
                    29,
                    typeOf<Int>(),
                    null
                )
            )
            true
        }

        val task = clause.build(postgres).atomicTasks.single()
        assertEquals(29, task.paramMap["__kronos_bound_22_mutation_delete_site_1_0_0"])
        assertTrue(task.statement is SqlDmlStatement.Delete)
    }

    /** A SET slot is applied after callback collection and keeps the value from this build. */
    @Test
    fun compiledScalarUpdateAssignmentBindsExecutionValue() {
        fun task(score: Int) = TestUser().update().set { row ->
            compiledSetSlot(
                this,
                "mutation_set_site_1",
                compiledColumn(row, "score"),
                score,
                typeOf<Int>(),
                null
            )
        }.cascade(false).build(postgres).atomicTasks.single()

        val first = task(64)
        val second = task(91)
        assertEquals(64, first.paramMap["__kronos_bound_19_mutation_set_site_1_0_0"])
        assertEquals(91, second.paramMap["__kronos_bound_19_mutation_set_site_1_0_0"])
        assertTrue(first.statement is SqlDmlStatement.Update)
    }

    /**
     * A SET and a WHERE can reuse a compiler slot. SQL emits the assignment first
     * even though WHERE registered its slot first. Repeated previews and a replacement
     * must use the current value without mutating the previously rendered task.
     */
    @Test
    fun scalarAssignmentSharesSlotIdWithPredicate() {
        val clause = TestUser().update().cascade(false)
        clause.context.captureCondition { row ->
            addCondition(compiledScalarComparison(
                this, "shared_write", 0x0001_0001L, SqlBinaryOperator.Equal, row, "id", 53, typeOf<Int>(), null
            ))
            true
        }
        fun assign(score: Int) = clause.set { row ->
            compiledSetSlot(this, "shared_write", compiledColumn(row, "score"), score, typeOf<Int>(), null)
        }
        val first = assign(31).build(postgres).atomicTasks.single()
        val second = assign(72).build(postgres).atomicTasks.single()
        val preview = clause.build(postgres).atomicTasks.single()

        // Update-time policy parameters, if present, occur between SET and WHERE.
        val before = first.parsed().jdbcParamList.toList()
        val after = second.parsed().jdbcParamList.toList()
        assertEquals(31, before.first())
        assertEquals(53, before.last())
        assertEquals(72, after.first())
        assertEquals(53, after.last())
        assertEquals(72, preview.parsed().jdbcParamList.toList().first())
    }

    /** A patch supersedes its earlier placeholder, including during a second preview. */
    @Test
    fun patchAndPolicyDoNotLeaveObsoleteSlots() {
        val clause = TestUser().update().set { row ->
            compiledSetSlot(this, "obsolete", compiledColumn(row, "score"), 41, typeOf<Int>(), null)
            compiledSetSlot(this, "policy", compiledColumn(row, "deleted"), true, typeOf<Boolean>(), null)
        }.patch("score" to 52).cascade(false)

        val first = clause.build(postgres).atomicTasks.single()
        val second = clause.build(postgres).atomicTasks.single()
        assertEquals(first.sql, second.sql)
        assertEquals(52, second.paramMap["scoreNew"])
        assertTrue(second.paramMap.keys.none { it.startsWith("__kronos_bound_") })
    }

    /** A typed setter and the parameter recorder must both see the captured nullable value. */
    @Test
    fun compiledNullAssignmentUsesItsRenderedNameForJdbcHints() {
        val task = TestUser().update().set { row ->
            compiledSetSlot(this, "nullable_set", compiledColumn(row, "username"), null, typeOf<String?>(), null)
        }.cascade(false).build(postgres).atomicTasks.single()
        val key = task.paramMap.keys.single { it.startsWith("__kronos_bound_") }
        assertEquals(null, task.paramMap.getValue(key))
        assertEquals(Types.VARCHAR, JdbcParameterTypeHints.from(task.stash)[key])
    }

    /** Access to either live view must expose the deferred field and disable direct consumption. */
    @Test
    fun observingTheFirstAssignmentKeepsTheMutableRecorderAuthoritative() {
        val row = TestUser()
        val score = compiledColumn(row, "score")
        val recorder = KTableForSet<TestUser>()
        compiledSetSlot(recorder, "first_score", score, 11, typeOf<Int>(), null)
        assertEquals(11, recorder.singleCompiledAssignment?.binding?.value)
        val values = recorder.fieldParamMap
        assertEquals(11, values[score])
        assertNull(recorder.singleCompiledAssignment)
        val targets = recorder.fields
        assertEquals(listOf(score), targets)
        recorder.setValue(score, 42)
        assertSame(values, recorder.fieldParamMap)
        assertSame(targets, recorder.fields)
        assertEquals(42, values[score])
        assertEquals(listOf(score, score), targets)
        assertNull(recorder.compiledAssignment(score))
    }

    /** A second assignment must materialize the first value before replacing or appending it. */
    @Test
    fun addingASecondAssignmentKeepsBothSlotsAndTheirOrder() {
        val task = TestUser().update().set { row ->
            compiledSetSlot(this, "first_score", compiledColumn(row, "score"), 12, typeOf<Int>(), null)
            compiledSetSlot(this, "second_name", compiledColumn(row, "username"), "neo", typeOf<String>(), null)
        }.cascade(false).build(postgres).atomicTasks.single()
        assertEquals(listOf<Any?>(12, "neo"), task.parsed().jdbcParamList.take(2))
    }

    /** A manual edit after a compiler callback must replace the original slot, including nulls. */
    @Test
    fun callbackCanOverrideTheFirstCompiledValueWithNull() {
        val task = TestUser().update().set { row ->
            val field = compiledColumn(row, "username")
            compiledSetSlot(this, "replace_me", field, "neo", typeOf<String>(), null)
            fieldParamMap.put(field, null)
        }.cascade(false).build(postgres).atomicTasks.single()
        assertNull(task.paramMap.getValue("usernameNew"))
        assertTrue(task.paramMap.keys.none { it.startsWith("__kronos_bound_") })
        assertEquals(Types.VARCHAR, JdbcParameterTypeHints.from(task.stash)["usernameNew"])
    }
}
