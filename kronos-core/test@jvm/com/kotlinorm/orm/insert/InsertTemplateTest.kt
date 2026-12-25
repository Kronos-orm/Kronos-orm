/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.serializedValueCodec
import com.kotlinorm.orm.CodecParameterRecord
import com.kotlinorm.orm.CodecStatus
import com.kotlinorm.orm.cascade.CascadeInsertChild
import com.kotlinorm.orm.cascade.CascadeInsertParent
import com.kotlinorm.beans.task.adjacentActions
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.appendGeneratedEntityField
import com.kotlinorm.utils.generatedEntityMap
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import com.kotlinorm.wrappers.SampleSqlServerJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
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
        assertSame(first.statement, next.statement)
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
        val rows = inserts.map { it.component3().single() }
        assertSame(rows[0].statement, rows[1].statement)
        assertNotSame(rows[0].statement, rows[2].statement)
        val batch = listOf(rows[0], rows[1]).adjacentActions().single() as KronosAtomicBatchTask
        assertSame(rows[0].statement, batch.statement)
        inserts.merge().execute(wrapper)
        assertEquals(listOf(listOf(1, 2)), wrapper.batches)
        assertSame(rows[0].statement, wrapper.batchStatements.single())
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

    /**
     * Drive both execution branches through the wrapper and inspect what JDBC receives.
     * The first ordinary execute must already own a slot layout, without requesting
     * toSqlStatement first. Batch rows share it but keep distinct values and SQL NULLs.
     */
    @Test
    fun directAndMergedExecutionsShareTheValuesSlotLayout() {
        val wrapper = RecordingWrapper()
        SubqueryOrder(1, 71, 8).insert().cascade(false).execute(wrapper)
        val layout = wrapper.layouts.single()
        val values = layout.statement.mode as SqlInsertMode.Values
        val slots = values.values.single().map { (it as SqlExpr.Parameter).parameter }
        assertEquals(List(3) { SqlParameter.SlotRef("insert_values", it) }, slots)
        assertEquals(listOf("id", "userId", "status"), layout.orderedNames)

        // The second row supplies a typed null. A later edit is local to the last row.
        val second = SubqueryOrder(2, 72, null).insert().cascade(false).build(wrapper)
        val third = SubqueryOrder(3, 73, 10).insert().cascade(false).build(wrapper)
        (third.component2() as InsertParameters)["status"] = 11
        listOf(second, third).merge().execute(wrapper)
        assertEquals(listOf(listOf(2, 3)), wrapper.batches)
        assertEquals(3, wrapper.layouts.size)
        assertTrue(wrapper.layouts.all { it === layout })
        assertEquals<List<List<Any?>>>(listOf(listOf(1, 71, 8), listOf(2, 72, null), listOf(3, 73, 11)), wrapper.jdbcRows)

        val preview = SubqueryOrder(4, 74, 12).insert().toSqlStatement(wrapper = wrapper, slotBindings = SqlSlotBindings())
        assertSame(layout.statement, preview)
    }

    /**
     * Warm the PostgreSQL shape once. An ordinary, non-null row should only read
     * its column list once, even with a generated identity and a database default.
     * The prepared statement still receives exactly one fresh row of values.
     */
    @Test
    fun postgresHotRowChecksOmissionsAndShapeInOnePass() {
        val wrapper = SamplePostgresJdbcWrapper()
        for (id in listOf(1, null)) {
            val row = TestUser(id = id, username = "first", score = 8)
            val first = row.insert().cascade(false).build(wrapper).atomicTasks.single()
            val clause = row.copy(username = "second").insert().cascade(false)
            val fields = clause.allColumns
            val reads = IntArray(fields.size)
            clause.allColumns = object : AbstractList<Field>() {
                override val size get() = fields.size
                override fun get(index: Int): Field {
                    reads[index]++
                    return fields[index]
                }
            }
            val next = clause.build(wrapper).atomicTasks.single()
            assertSame(first.statement, next.statement)
            assertEquals("second", next.paramMap["username"])
            assertEquals(id != null, "id" in next.paramMap)
            assertFalse("gender" in next.paramMap)
            assertTrue(reads.all { it == 1 }, reads.contentToString())
        }
    }

    /** An omitted default must never provide the null hint for a different physical column. */
    @Test
    fun omittedAliasCannotOverrideTheIncludedFieldsJdbcType() {
        val wrapper = SamplePostgresJdbcWrapper()
        val amount = Field("amount", "value", com.kotlinorm.enums.KColumnType.INT)
        val omitted = Field("label", "value", com.kotlinorm.enums.KColumnType.VARCHAR, defaultValue = "unknown")
        val fields = listOf(amount, omitted)
        repeat(2) {
            val task = bindInsertRow(wrapper, "insert_hint_test", fields, mapOf("value" to null), mapOf("value" to amount), null)
            assertEquals(java.sql.Types.INTEGER, JdbcParameterTypeHints.from(task.stash)["value"])
            assertFalse("label" in task.sql)
        }
    }

    /** A provider may choose a different tenant on the next insert, never halfway through this one. */
    @Test
    fun directInsertResolvesTheTenantOncePerExecution() {
        val original = Kronos.dataSource
        val first = RecordingWrapper()
        val second = RecordingWrapper()
        val clause = TestUser(id = 7).insert().cascade(false)
        var resolutions = 0
        try {
            Kronos.dataSource = { if (++resolutions == 1) first else second }
            clause.execute(null)
            clause.execute(null)
            assertEquals(2, resolutions)
            assertEquals(listOf(7), first.ids)
            assertEquals(listOf(7), second.ids)
        } finally {
            Kronos.dataSource = original
        }
    }

    /**
     * The two adjacent pairs can share the same template, but an explicit default in
     * the middle has its own SQL and must execute between them. The first pair also
     * needs a score hint even though its first row supplies a non-null score.
     */
    @Test
    fun alternatingBatchShapesPreserveOrderAndMergedNullHints() {
        val wrapper = RecordingWrapper()
        val tasks = (1..5).map { id ->
            TestUser(id = id, gender = if (id == 3) 0 else null, score = if (id == 2) null else id)
                .insert().cascade(false).build(wrapper)
        }
        tasks.merge().execute(wrapper)
        assertEquals(listOf(listOf(1, 2), listOf(4, 5)), wrapper.batches)
        assertEquals(listOf(3), wrapper.ids)
        assertEquals(listOf<Any?>(1, 2, 3, 4, 5), wrapper.jdbcRows.map { it.first() })
        assertEquals(java.sql.Types.INTEGER, wrapper.batchHints.first()["score"])
        assertFalse("score" in wrapper.batchHints.last())
        assertSame(wrapper.layouts.first(), wrapper.layouts.last())
        assertNotSame(wrapper.layouts.first(), wrapper.layouts[2])
    }

    /** A reused layout must encode each new collection once, even when JDBC parses a batch. */
    @Test
    fun batchSerializesTheCurrentRowsExactlyOnce() {
        val wrapper = RecordingWrapper()
        var encodes = 0
        val registration = Kronos.registerValueCodec(serializedValueCodec(
            encode = { value, _ ->
                encodes++
                (value as List<*>).joinToString()
            },
            decode = { _, _ -> error("Insert binding must only encode") }
        ))
        try {
            val tasks = listOf(CodecStatus.ACTIVE, CodecStatus.BLOCKED).mapIndexed { index, status ->
                CodecParameterRecord(id = index + 1, history = listOf(status))
                    .insert().cascade(false).build(wrapper)
            }
            tasks.merge().execute(wrapper)
            val history = wrapper.layouts.first().positions.getValue("history")
            assertEquals(listOf<Any?>("ACTIVE", "BLOCKED"), wrapper.jdbcRows.map { it[history] })
            assertEquals(2, encodes)
        } finally {
            registration.close()
        }
    }

    /**
     * The recording transaction stages writes until its outer block returns. A failing
     * child must propagate through both transaction boundaries and discard the root.
     * The next execution receives fresh generated keys even with identical INSERT SQL.
     */
    @Test
    fun failedCascadeRollsBackAndTheNextParentGetsItsOwnKey() {
        val wrapper = object : SampleMysqlJdbcWrapper() {
            val committed = mutableListOf<String>()
            val attemptedParentIds = mutableListOf<Any?>()
            private val pending = mutableListOf<String>()
            private var depth = 0
            private var key = 100L

            /** Only the outer transaction owns the staged rows and may publish them. */
            override fun <T> transact(
                isolation: TransactionIsolation?,
                timeout: Int?,
                block: TransactionScope.() -> T
            ): T {
                depth++
                try {
                    val result = TransactionScope().block()
                    if (depth == 1) committed.addAll(pending)
                    return result
                } finally {
                    if (--depth == 0) pending.clear()
                }
            }

            override fun update(task: KAtomicActionTask): Int {
                val name = task.paramMap.getValue("name") as String
                if ("parentId" in task.paramMap) attemptedParentIds.add(task.paramMap["parentId"])
                check(name != "fail") { "child failed" }
                pending.add(name)
                task.lastInsertId = ++key
                return 1
            }
        }
        val failed = CascadeInsertParent(name = "first", children = listOf(CascadeInsertChild(name = "fail")))
        val failure = assertFailsWith<IllegalStateException> { failed.insert().execute(wrapper) }
        assertEquals("child failed", failure.message)
        assertTrue(wrapper.committed.isEmpty())

        val child = CascadeInsertChild(name = "child")
        val next = CascadeInsertParent(name = "second", children = listOf(child))
        next.insert().execute(wrapper)
        assertEquals(listOf("second", "child"), wrapper.committed)
        assertEquals(listOf<Any?>(101, 102), wrapper.attemptedParentIds)
        assertEquals(102, next.id)
        assertEquals(102, child.parentId)
        assertEquals(103, child.id)
    }

    /**
     * Reproduce the wide generated export with one omitted default and reversed
     * target columns. The second row has a live mutable view, while the first
     * binds directly from its compact snapshot. Both tasks must retain JDBC order.
     */
    @Test
    fun postgresWideInsertChecksNamesAfterOmissionAndReordering() {
        val wrapper = SamplePostgresJdbcWrapper()
        val fields = List(17) { index ->
            Field("c$index", "p$index", com.kotlinorm.enums.KColumnType.INT,
                defaultValue = if (index == 3) "0" else null)
        }.reversed()
        val names = fields.associateBy { it.name }
        fun bind(base: Int, edit: Boolean): List<Any?> {
            val row = generatedEntityMap(23)
            repeat(17) { index ->
                appendGeneratedEntityField(row, "p$index", if (index == 3 || index == 8) null else base + index)
            }
            if (edit) row.entries.first().setValue(-1)
            val task = bindInsertRow(wrapper, "wide_insert", fields, row, names, null)
            assertFalse("p3" in task.paramMap)
            assertEquals(java.sql.Types.INTEGER, JdbcParameterTypeHints.from(task.stash)["p8"])
            return task.parsed().jdbcParamList.toList()
        }
        val order = (16 downTo 0).filter { it != 3 }
        assertEquals<List<Any?>>(order.map { if (it == 8) null else it }, bind(0, false))
        assertEquals<List<Any?>>(order.map { if (it == 8) null else if (it == 0) -1 else 20 + it }, bind(20, true))
    }

    private class RecordingWrapper : SampleMysqlJdbcWrapper() {
        val layouts = mutableListOf<InsertSlotLayout>()
        val jdbcRows = mutableListOf<List<Any?>>()
        val ids = mutableListOf<Int>()
        val batches = mutableListOf<List<Int>>()
        val batchHints = mutableListOf<Map<String, Int>>()
        val batchStatements = mutableListOf<com.kotlinorm.syntax.statement.SqlStatement?>()
        val updateDepths = mutableListOf<Int>()
        private var depth = 0

        /** Track nesting through exceptions as well as successful execution. */
        override fun <T> transact(
            isolation: TransactionIsolation?,
            timeout: Int?,
            block: TransactionScope.() -> T
        ): T {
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
            layouts.add((task.paramMap as InsertParameters).layout)
            jdbcRows.add(task.parsed().jdbcParamList.toList())
            ids.add(task.paramMap.getValue("id") as Int)
            return 1
        }

        override fun batchUpdate(task: KronosAtomicBatchTask): IntArray {
            batchHints.add(JdbcParameterTypeHints.from(task.stash))
            val rows = task.executionEntries
            for (row in rows) layouts.add((row as InsertParameters).layout)
            for (parsed in task.parsedSqlArr()) jdbcRows.add(parsed.jdbcParamList.toList())
            batches.add(rows.map { it.getValue("id") as Int })
            batchStatements.add(task.statement)
            return IntArray(rows.size) { 1 }
        }
    }
}
