/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.orm.cascade.CascadeInsertChild
import com.kotlinorm.orm.cascade.CascadeInsertParent
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SampleSqlServerJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class InsertTemplateTest : MysqlTestBase() {
    /**
     * A cached shape must not carry row data or driver state to the next task. A null score
     * needs a type hint, while a later populated score with the same SQL shape does not.
     */
    @Test
    fun identicalSqlKeepsRowValuesAndGeneratedKeysIndependent() {
        val first = TestUser(username = "first").insert().withId().build().component3().single()
        first.generatedKeys.add(31L)
        first.stash["custom"] = true
        val next = TestUser(username = "next", score = 7).insert().build().component3().single()
        assertEquals(first.sql, next.sql)
        assertNotSame(first.paramMap, next.paramMap)
        assertEquals("first", first.paramMap["username"])
        assertEquals("next", next.paramMap["username"])
        assertEquals(7, next.paramMap["score"])
        assertTrue("score" in JdbcParameterTypeHints.from(first.stash))
        assertFalse("score" in JdbcParameterTypeHints.from(next.stash))
        assertFalse("custom" in next.stash)
        assertTrue(next.generatedKeys.isEmpty())
        assertEquals(null, next.generatedKeyField)
    }

    /** An explicit zero is a supplied value even though the database default is also zero. */
    @Test
    fun alternatingDefaultsAndIdentityProduceDifferentColumnLists() {
        val omitted = TestUser(username = "alpha").insert().build().component3().single()
        val supplied = TestUser(id = 2, gender = 0).insert().build().component3().single()
        val repeated = TestUser(username = "beta").insert().build().component3().single()
        assertFalse("gender" in omitted.paramMap || "id" in omitted.paramMap)
        assertEquals(0, supplied.paramMap["gender"])
        assertEquals(2, supplied.paramMap["id"])
        assertEquals(omitted.sql, repeated.sql)
        assertFalse("gender" in repeated.paramMap || "id" in repeated.paramMap)
    }

    /**
     * An upsert can supply a key after a previous preview requested a generated identity.
     * Rebuilding must recalculate the column layout without changing the earlier task or
     * picking up an entity mutation that happened after clause creation.
     */
    @Test
    fun preparedKeyReplacesGeneratedKeyRequestWithoutReplacingTheRowSnapshot() {
        val row = TestUser(username = "snapshot", gender = 1)
        val insert = row.insert().withId()
        val generated = insert.build().component3().single()
        row.username = "changed"
        val prepared = insert.withPreparedPrimaryKey("id", 12).build().component3().single()
        assertEquals("id", generated.generatedKeyField?.name)
        assertFalse("id" in generated.paramMap)
        assertEquals(null, prepared.generatedKeyField)
        assertEquals(12, prepared.paramMap["id"])
        assertEquals("snapshot", prepared.paramMap["username"])
        assertEquals(null, row.id)
    }

    /**
     * Two layouts can have the same size and column set but a different binding order.
     * Check both the immediate switch and the return to the earlier cached layout.
     */
    @Test
    fun reorderingFullySuppliedColumnsAlsoReordersBindings() {
        val insert = TestUser(id = 12, username = "row", gender = 1, score = 7).insert()
        val columns = insert.allColumns
        val first = insert.build().component3().single()
        insert.allColumns = columns.reversed()
        val reversed = insert.build().component3().single()
        insert.allColumns = columns
        val restored = insert.build().component3().single()
        assertEquals(first.paramMap.keys.toList().reversed(), reversed.paramMap.keys.toList())
        assertEquals(insert.toSqlStatement(), restored.statement)
        assertEquals(first.sql, restored.sql)
        assertEquals(first.paramMap.keys.toList(), restored.paramMap.keys.toList())
    }

    /** The same table and fields must still use the wrapper's current identifier quoting. */
    @Test
    fun changingDialectsDoesNotReuseQuotedSql() {
        val insert = TestUser(id = 1).insert()
        val mysql = insert.build(SampleMysqlJdbcWrapper()).component3().single()
        val sqlServer = insert.build(SampleSqlServerJdbcWrapper).component3().single()
        assertTrue("`tb_user`" in mysql.sql)
        assertTrue("[tb_user]" in sqlServer.sql)
    }

    /** One wrapper can expose custom quoting without changing its database family or dbType. */
    @Test
    fun sameWrapperSupportsDifferentStandardDialectSettings() {
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override var sqlDialect = SqlDialect.Standard
        }
        val insert = TestUser(id = 1).insert()
        val standard = insert.build(wrapper).component1()
        wrapper.sqlDialect = SqlDialect.Standard.copy(leftQuote = "[", rightQuote = "]")
        val bracketed = insert.build(wrapper).component1()
        assertTrue("\"tb_user\"" in standard)
        assertTrue("[tb_user]" in bracketed)
    }

    /**
     * A dynamic mapping can rename a physical column or its binding independently.
     * Each template must keep the names from its own snapshot when the fields are reused.
     */
    @Test
    fun mappingChangesAreCapturedByValue() {
        val wrapper = SampleMysqlJdbcWrapper()
        val field = Field("old_column", "value")
        val fields = listOf(field)
        val original = insertTemplate(wrapper, "ledger", fields)
        // Bind after both mutations so an accidental reference to the mutable Field becomes visible.
        field.columnName = "new_column"
        val renamed = insertTemplate(wrapper, "ledger", fields)
        field.name = "newValue"
        val rebound = insertTemplate(wrapper, "ledger", fields)
        val values = mapOf("value" to 1, "newValue" to 2)
        val first = original.bind(wrapper, values, emptyMap(), fields, null)
        val second = renamed.bind(wrapper, values, emptyMap(), fields, null)
        val third = rebound.bind(wrapper, values, emptyMap(), fields, null)
        assertTrue("`old_column`" in first.sql)
        assertTrue("`new_column`" in second.sql)
        assertEquals(mapOf<String, Any?>("value" to 1), second.paramMap)
        assertEquals(mapOf<String, Any?>("newValue" to 2), third.paramMap)
        val other = insertTemplate(wrapper, "other", fields).bind(wrapper, values, emptyMap(), fields, null)
        assertTrue("`other`" in other.sql)
    }

    /**
     * Tasks expose their AST to interceptors. Even an unchecked JVM cast must not allow an
     * interceptor to replace a column or placeholder in another execution of this template.
     */
    @Test
    fun sharedStatementRejectsEditsToColumnsAndValues() {
        val row = TestUser(id = 1, username = "initial")
        val statement = row.insert().build().component3().single().statement as SqlDmlStatement.Insert
        val mode = statement.mode as SqlInsertMode.Values
        // Probe both levels of the row structure as well as the identifiers exposed by the AST.
        assertReadOnly(statement.columns)
        assertReadOnly(statement.columns.first().parts)
        assertReadOnly(mode.values)
        assertReadOnly(mode.values.single())
        val next = TestUser(id = 2, username = "later").insert()
        assertEquals(next.toSqlStatement(), next.build().component3().single().statement)
    }

    private fun assertReadOnly(items: List<*>) {
        if (items is MutableList<*>) assertFailsWith<UnsupportedOperationException> { items.clear() }
    }

    /**
     * Identical parent SQL can require a different execution hook for each row.
     * Only a parent with an active child relation needs key retrieval for the child insert.
     */
    @Test
    fun childHooksAndIdentityRequestsDoNotLeakBetweenParents() {
        val child = CascadeInsertChild(name = "child")
        val parent = CascadeInsertParent(name = "parent", children = listOf(child))
        val withChild = parent.insert().build()
        val withoutChild = parent.copy(children = null).insert().build()
        val disabled = parent.insert().cascade(false).build()
        assertEquals(withChild.component1(), withoutChild.component1())
        assertTrue(withChild.afterExecute != null)
        assertEquals("id", withChild.component3().single().generatedKeyField?.name)
        assertEquals(null, withoutChild.afterExecute)
        assertEquals(null, withoutChild.component3().single().generatedKeyField)
        assertEquals(null, disabled.afterExecute)
    }

    /**
     * Explicit merging preserves parameter order and never groups different runtime tables.
     * The first two rows should form a batch, leaving the third as an independent insert.
     */
    @Test
    fun explicitBatchUsesTheCurrentTableAndTheOriginalRowOrder() {
        val wrapper = RecordingWrapper()
        val first = TestUser(id = 1).apply { __tableName = "ledger_a" }
        val second = TestUser(id = 2).apply { __tableName = "ledger_a" }
        val third = TestUser(id = 3).apply { __tableName = "ledger_b" }
        val inserts = listOf(first, second, third).map { it.insert().build(wrapper) }
        inserts.merge().execute(wrapper)
        assertEquals(listOf(listOf(1, 2)), wrapper.batches)
        assertEquals(listOf(3), wrapper.ids)
    }

    /** Repeated calls inside one outer transaction must submit exactly one update for each row. */
    @Test
    fun repeatedExecutionDoesNotCoalesceRows() {
        val wrapper = RecordingWrapper()
        val ids = (1..100).toList()
        wrapper.transact(null, null) {
            for (id in ids) TestUser(id = id).insert().execute(wrapper)
        }
        assertEquals(ids, wrapper.ids)
        // Every insert still enters the wrapper's nested transaction policy.
        assertEquals(List(100) { 2 }, wrapper.updateDepths)
        assertTrue(wrapper.batches.isEmpty())
    }

    private class RecordingWrapper : SampleMysqlJdbcWrapper() {
        val ids = mutableListOf<Int>()
        val batches = mutableListOf<List<Int>>()
        val updateDepths = mutableListOf<Int>()
        private var depth = 0

        /** Track nesting through exceptions as well as successful execution. */
        override fun transact(
            isolation: TransactionIsolation?,
            timeout: Int?,
            block: TransactionScope.() -> Any?
        ): Any? {
            depth++
            return try {
                TransactionScope().block()
            } finally {
                // A completed child must not affect the next sibling's depth.
                depth--
            }
        }

        override fun update(task: KAtomicActionTask): Int {
            updateDepths.add(depth)
            ids.add(task.paramMap.getValue("id") as Int)
            return 1
        }

        override fun batchUpdate(task: KronosAtomicBatchTask): IntArray {
            val rows = task.executionEntries
            batches.add(rows.map { it.getValue("id") as Int })
            return IntArray(rows.size) { 1 }
        }
    }
}
