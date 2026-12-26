/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.database.SelectSqlTemplates
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class JoinSqlTemplateTest : MysqlTestBase() {
    /** Generate independent plans to exercise alias, ordering and ON/WHERE parameter collisions. */
    private fun query(invoiceId: Int, customerId: Int) =
        SourceIdentityCustomer().join(SourceIdentityInvoice()) { customer, invoice ->
            innerJoin { customer.id == invoice.customerId && invoice.id == invoiceId }
                .select { [customer.id, customer.name, invoice.id.alias("invoiceId"), invoice.customerId] }
                .where { customer.id == customerId }
                .orderBy { [customer.id, invoice.id] }
        }.toSqlQueryPlan()

    /**
     * Identical JOINs share syntax only. The complete projected column metadata
     * and both condition parameter maps must survive first and repeated renders.
     */
    @Test
    fun physicalJoinRebindsNamedParametersInBothDialects() {
        val cache = SelectSqlTemplates()
        val first = query(3, 4)
        val second = query(5, 6)
        for (dialect in listOf(SqlDialect.MySql, SqlDialect.PostgreSql)) {
            val cold = cache.render(first.query as SqlQuery.Select, dialect, first.parameters)
            val select = second.query as SqlQuery.Select
            val warm = cache.render(select, dialect, second.parameters)
            // A hit has the same SQL string but independently bound values.
            assertSame(cold.sql, warm.sql)
            assertEquals(setOf<Any?>(5, 6), warm.parameters.values.toSet())
            assertEquals(select.toRenderedSql(SqlRenderContext(dialect, second.parameters)), warm)
        }
    }

    /**
     * A caller may mutate identifier parts after rendering. An ON column change,
     * an alias change or an outer join must all produce the current syntax, even
     * when only one nested operand has changed.
     */
    @Test
    fun mutableJoinInputsCannotCorruptTheSnapshot() {
        val cache = SelectSqlTemplates()
        val parts = mutableListOf("parent")
        val column = SqlExpr.Column("c", "parent", identifier = SqlIdentifier(parts))
        val on = SqlExpr.Binary(column, SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("id")))
        val table = SqlTable.Ident("child", SqlTableAlias("c"))
        val join = SqlTable.Join(SqlTable.Ident("root"), SqlJoinType.Inner, table, SqlJoinCondition.On(on))
        val projection = listOf(SqlSelectItem.Expr(SqlExpr.Column("root", "id")))
        val values = mapOf("id" to 5)
        val dialect = SqlDialect.PostgreSql
        fun render(source: SqlTable): String {
            val select = SqlQuery.Select(select = projection, from = listOf(source))
            val result = cache.render(select, dialect, values)
            assertEquals(select.toRenderedSql(SqlRenderContext(dialect, values)), result)
            return result.sql
        }
        val original = render(join)
        parts[0] = "owner"
        assertNotEquals(original, render(join))
        // Restore the identifier to test alias and join type independently.
        parts[0] = "parent"
        assertNotEquals(original, render(join.copy(joinType = SqlJoinType.Left)))
        assertNotEquals(original, render(join.copy(left = SqlTable.Ident("root", SqlTableAlias("r")))))
        assertEquals(original, render(join))
    }

    /**
     * A physical JOIN can share its columns while changing its relation and sort order.
     * Rebuild each side independently so a warm snapshot cannot supply an old ON or ORDER.
     */
    @Test
    fun identicalProjectionKeepsCurrentJoinAndOrdering() {
        val first = SourceIdentityCustomer().join(SourceIdentityInvoice()) { customer, invoice ->
            innerJoin { customer.id == invoice.customerId }
                .select { [customer.name, invoice.amount] }
                .orderBy { [customer.id, invoice.id] }
        }.toSqlQueryPlan().query as SqlQuery.Select
        val second = SourceIdentityCustomer().join(SourceIdentityInvoice()) { customer, invoice ->
            leftJoin { customer.id == invoice.id }
                .select { [customer.name, invoice.amount] }
                .orderByDesc { [invoice.id, customer.id] }
        }.toSqlQueryPlan().query as SqlQuery.Select
        val left = first.from.single() as SqlTable.Join
        val right = second.from.single() as SqlTable.Join
        assertEquals(SqlJoinType.Inner, left.joinType)
        assertEquals(SqlJoinType.Left, right.joinType)
        assertNotEquals(left.condition, right.condition)
        assertEquals(first.orderBy.map { it.expr }.reversed(), second.orderBy.map { it.expr })
        assertEquals(listOf(SqlOrdering.Asc, SqlOrdering.Asc), first.orderBy.map { it.ordering })
        assertEquals(listOf(SqlOrdering.Desc, SqlOrdering.Desc), second.orderBy.map { it.ordering })
    }

    /**
     * Late names and slots must belong only to this render. Null patches override old
     * values without removing the key, and a repeated slot preserves both occurrences.
     */
    @Test
    fun joinBindingsSeparateRepeatedSlotsAndNullablePatches() {
        val context = SourceIdentityCustomer().join(SourceIdentityInvoice()) { customer, invoice ->
            innerJoin { customer.id == invoice.customerId }.select { [customer.name, invoice.amount] }
        }.context
        val empty = context.snapshotBindings()
        val slot = SqlParameter.SlotRef("join", 1)
        context.compiledSqlSlots.bind(slot, SqlSlotBinding(1, null))
        context.compiledSqlSlots.bind(slot, SqlSlotBinding(2, null))
        context.parameterValues.putAll(mapOf("a" to 1, "b" to 2))
        context.patchValues["a"] = null
        val snapshot = context.snapshotBindings()
        context.compiledSqlSlots.clear()
        context.parameterValues["a"] = 3
        context.patchValues.clear()

        assertNull(empty.boundSlots)
        assertEquals(emptyMap(), empty.values)
        assertEquals(mapOf<String, Any?>("a" to null, "b" to 2), snapshot.values)
        assertEquals(1, snapshot.slots.binding(slot, 0).value)
        assertEquals(2, snapshot.slots.binding(slot, 1).value)
        empty.slots.bind(slot, SqlSlotBinding(42, null))
        assertEquals(42, empty.boundSlots?.binding(slot, 0)?.value)
        assertNull(context.snapshotBindings().boundSlots)
    }

    /** Two references that compare equal must keep their own snapshots in the direct pair. */
    @Test
    fun twoSourceSnapshotsResolveTheLastIdenticalReference() {
        val a = SourceIdentityCustomer()
        val b = SourceIdentityCustomer()
        var capture = 0
        val distinct = JoinSourceSnapshot.capture(listOf(a, b)) { capture++ }
        assertEquals(0, distinct[a])
        assertEquals(1, distinct[b])
        assertNull(distinct[SourceIdentityCustomer()])
        val repeated = JoinSourceSnapshot.capture(listOf(a, a)) { capture++ }
        assertEquals(3, repeated[a])
        assertNull(repeated[b])
        assertEquals(4, capture)
    }

    /**
     * Equal entities can have separate aliases. Repeating the same reference,
     * however, resolves its last occurrence for both small and wide JOIN trees.
     */
    @Test
    fun sourceSnapshotsResolveByIdentityInDeclarationOrder() {
        for (size in listOf(3, 12)) {
            val first = SourceIdentityCustomer()
            val sources = List(size) { SourceIdentityCustomer() } + first + first
            var captures = 0
            val snapshot = JoinSourceSnapshot.capture(sources) { captures++ }
            // Reads must never recapture state or merge structurally equal rows.
            assertEquals(size + 1, snapshot[first])
            assertEquals(0, snapshot[sources.first()])
            assertNull(snapshot[SourceIdentityCustomer()])
            // The identity lookup above sees the last occurrence. ON rewrites
            // instead need each value, even when the same row was exported twice.
            val occurrences = mutableListOf<Int>()
            snapshot.forEachOccurrence { row, value ->
                assertSame(sources[value], row)
                occurrences.add(value)
            }
            assertEquals(sources.indices.toList(), occurrences)
            assertEquals(sources.size, captures)
        }
    }
}
