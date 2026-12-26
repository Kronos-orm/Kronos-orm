/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.OrderedSqlParameters
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.statement.mutationTable
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.RenderedSqlSlotOccurrence
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class UpdateSqlTemplateTest {
    private fun assignment(column: String) = SqlUpdateSetPair(
        SqlAssignmentTarget.Column(SqlIdentifier.of(column)),
        SqlExpr.Parameter(SqlParameter.Named(column))
    )

    /** A hit must use new row values. Reordering the caller-owned list changes the SQL. */
    @Test
    fun reuseRequiresIdenticalAssignmentsAndDialect() {
        val templates = UpdateSqlTemplates()
        val columns = mutableListOf(assignment("score"), assignment("age"))
        val where = SqlExpr.Binary(
            SqlExpr.Column(columnName = "id"), SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("id"))
        )
        val update = SqlDmlStatement.Update(SqlTable.Ident("players"), columns, where)
        val pg = SqlDialect.PostgreSql
        val values = mapOf("score" to 91, "age" to 32, "id" to 7)
        val first = templates.render(update, pg, values)
        val second = templates.render(update, pg, values + ("score" to 55))
        assertSame(first.sql, second.sql)
        assertEquals(listOf<Any?>(55, 32, 7), second.orderedParameters)

        // A mutation of the original caller list must never change the frozen key.
        columns.reverse()
        for (dialect in listOf(pg, SqlDialect.MySql)) {
            val expected = update.toRenderedSql(SqlRenderContext(dialect, values))
            assertEquals(expected, templates.render(update, dialect, values))
        }
    }

    /** Capture the range before SET. JDBC consumes the final SQL order, even on a template hit. */
    private fun rangeTask(name: String?, start: Int): KronosAtomicActionTask {
        val slots = SqlSlotBindings()
        fun bind(site: String, value: Any?): SqlExpr.Parameter {
            val slot = SqlParameter.SlotRef(site, 0)
            slots.bind(slot, SqlSlotBinding(value, null))
            return SqlExpr.Parameter(slot)
        }

        val id = SqlExpr.Column("players", "id")
        val low = SqlExpr.Binary(id, SqlBinaryOperator.GreaterThanEqual, bind("low", start))
        val high = SqlExpr.Binary(id, SqlBinaryOperator.LessThan, bind("high", start + 100))
        val pair = SqlUpdateSetPair(SqlAssignmentTarget.Column(SqlIdentifier.of("name")), bind("set", name))
        val statement = SqlDmlStatement.Update(
            SqlTable.Ident("players"), listOf(pair), SqlExpr.Binary(low, SqlBinaryOperator.And, high)
        )
        val result = statement.renderForCore(SamplePostgresJdbcWrapper(), emptyMap(), slotBindings = slots)
        return KronosAtomicActionTask(result.sql, result.parameters)
    }

    /**
     * A cache hit must not retain the previous row or expose its JDBC array. A hook may
     * alter the SQL, repeat a name or edit a live map entry after parsing but before binding.
     */
    @Test
    fun cachedWriteHonorsEditedSqlAndLiveRowViews() {
        val first = rangeTask("first", 3)
        val next = rangeTask(null, 4)
        val indexed = assertIs<OrderedSqlParameters>(next.paramMap)
        val parsed = next.parsed()
        val names = parsed.jdbcParameterNames
        assertEquals(listOf<Any?>(null, 4, 104), indexed.copyValuesInOrder(names)?.toList())
        assertEquals(listOf<Any?>("first", 3, 103), first.parsed().jdbcParamList.toList())

        // Keep the same arity. Matching only the length would return the old order.
        next.sql = "UPDATE players SET name = :${names[0]} WHERE id < :${names[2]} AND id >= :${names[1]}"
        assertEquals(listOf<Any?>(null, 104, 4), next.parsed().jdbcParamList.toList())
        next.sql += " AND id <> :${names[1]}"
        assertEquals(listOf<Any?>(null, 104, 4, 4), next.parsed().jdbcParamList.toList())

        val editable = next.paramMap as MutableMap<String, Any?>
        editable.entries.first().setValue("changed")
        assertNull(indexed.copyValuesInOrder(names))
        assertEquals(listOf<Any?>("changed", 4, 104), parsed.jdbcParamList.toList())
        assertEquals(listOf<Any?>("third", 5, 105), rangeTask("third", 5).parsed().jdbcParamList.toList())
    }

    /** A repeated, hidden or expanding placeholder cannot be bound as one scalar per name. */
    @Test
    fun incompleteOrNonBijectiveOrdersRemainOrdinaryLists() {
        val slot = RenderedSqlSlotOccurrence("item", SqlParameter.SlotRef("assignment", 0), 0)
        val sql = RenderedSql(
            sql = "UPDATE players SET name = :item",
            parameterNames = listOf("item"),
            slotOccurrences = listOf(slot),
            parameterLayoutComplete = true
        )
        assertIs<UniqueParameterOrder>(sql.snapshotUniqueParameterOrder())
        val layouts = listOf(
            sql.copy(parameterLayoutComplete = false),
            sql.copy(parameters = mapOf("item" to null)),
            sql.copy(listParameterOccurrences = setOf(0)),
            sql.copy(parameterNames = listOf("other")),
            sql.copy(parameterNames = listOf("item", "item")),
            sql.copy(parameterNames = listOf("item", "item"), slotOccurrences = listOf(slot, slot)),
            sql.copy(
                parameterNames = listOf("item", "other"),
                slotOccurrences = listOf(slot, slot.copy(parameterName = "other"))
            ),
            sql.copy(slotOccurrences = listOf(slot.copy(occurrenceIndex = 1)))
        )
        for (layout in layouts) {
            val frozen = layout.snapshotUniqueParameterOrder()
            assertFalse(frozen is UniqueParameterOrder)
            assertEquals(layout.parameterNames, frozen)
        }
    }

    /** A compiler-owned range can cross the planner and renderer without copying its children. */
    @Test
    fun frozenScalarRangeKeepsIdentityAcrossTemplateSnapshots() {
        val low = CompiledSqlAstCache.scalarComparison(
            "score_low", 1L, "players", "score", SqlBinaryOperator.GreaterThanEqual, false
        )
        val high = CompiledSqlAstCache.scalarComparison(
            "score_high", 1L, "players", "score", SqlBinaryOperator.LessThan, false
        )
        val range = SqlExpr.Binary(low, SqlBinaryOperator.And, high)
        assertSame(range, range.snapshotPredicate())
        val table = mutationTable("players")
        assertSame(table, table.snapshot())
        val ordinary = SqlExpr.Column("players", "score")
        assertEquals(ordinary, low.left)
        assertEquals(ordinary.hashCode(), low.left.hashCode())
    }

    /**
     * A handwritten branch can mix a frozen sibling with live qualifier and IN lists.
     * A snapshot must isolate each mutable descendant while sharing its stable sibling.
     */
    @Test
    fun nestedMutablePartsCannotAlterFrozenPredicate() {
        val parts = mutableListOf("players")
        val column = snapshotColumn("players", "score").copy(qualifier = SqlIdentifier(parts))
        val values = mutableListOf(SqlExpr.Parameter(SqlParameter.Named("a")))
        val membership = SqlExpr.In(column, SqlInRightOperand.Values(values))
        val fixed = SqlExpr.Binary(snapshotColumn(null, "id"), SqlBinaryOperator.Equal, values.single())
        val combined = SqlExpr.Binary(fixed, SqlBinaryOperator.And, membership)
        val frozen = assertIs<SqlExpr.Binary>(combined.snapshotPredicate())
        assertNotSame(combined, frozen)
        assertSame(fixed, frozen.left)

        parts[0] = "teams"
        values[0] = SqlExpr.Parameter(SqlParameter.Named("b"))
        val saved = assertIs<SqlExpr.In>(frozen.right)
        assertEquals(SqlExpr.Column("players", "score"), saved.expr)
        assertEquals(SqlInRightOperand.Values(listOf(fixed.right)), saved.`in`)
    }
}
