/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.orm.delete.delete
import com.kotlinorm.orm.select.filter
import com.kotlinorm.orm.update.update
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.PostgresTestBase
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import java.sql.Types
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MutationBindingTest : PostgresTestBase() {
    private val postgres = SamplePostgresJdbcWrapper()

    /**
     * Physical range deletion keeps both bounds when the table is routed at runtime.
     * The original DELETE event type must also survive a logical delete rendered as UPDATE.
     */
    @Test
    fun routedRangeDeletePreservesBindingAndOperationType() {
        val row = TestUser().apply { __tableName = "tb_user_tenant" }
        val range = row.filter { it.id >= 10001 && it.id < 10101 }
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
        val range = TestUser().filter { it.id >= 10001 && it.id < 10101 }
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
}
