/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.functions.bindOrder
import com.kotlinorm.functions.bindWhere
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.compiledFieldFilter
import com.kotlinorm.functions.compiledProjectField
import com.kotlinorm.functions.compiledSortColumn
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

private class BoundRow(val id: Int, val name: String)

/** Verify the compiler ABI at the boundary before physical SELECT caching can hide a rebuilt node. */
class BoundSelectAstTest : MysqlTestBase() {
    private val wrapper = SampleMysqlJdbcWrapper()
    private val intType = typeOf<Int>()
    private val projection = physicalColumn("name", "name")
    private val order = SqlOrderingItem(snapshotColumn(null, "id"), SqlOrdering.Asc)
    private val slot = SqlParameter.SlotRef("bound_id", 0)
    private val test = SqlExpr.Binary(
        snapshotColumn("reuse_parent", "id"), SqlBinaryOperator.Equal, SqlExpr.Parameter(slot)
    )

    private fun projected() =
        ReuseParent().selectGeneratedProjection<ReuseParent, ReuseParent, ReuseParent>("name", projection)

    /**
     * Every query uses the same AST objects but resolves its own typed parameter.
     * Reading the values after both calls also checks that binding the second row
     * cannot overwrite the field or value already published in the first scope.
     */
    @Test
    fun staticNodesAreReusedWithoutSharingParameters() {
        fun read(id: Int) = projected().bindWhere(test, "id", id, intType).bindOrder(order, "id")
        val first = read(3)
        val second = read(9)
        for (clause in listOf(first, second)) {
            val context = clause.context
            assertSame(projection, requireNotNull(context.physicalSelection).items.single())
            assertSame(test, context.where)
            assertSame(order, (context.orderByItems.single() as SelectOrderItem.FieldItem).syntax)
            assertEquals(intType, context.compiledSqlSlots.binding(slot, 0).sourceType)
        }
        assertNotSame(first.context.compiledSqlSlots, second.context.compiledSqlSlots)
        assertEquals(3, first.context.compiledSqlSlots.binding(slot, 0).value)
        assertEquals(9, second.context.compiledSqlSlots.binding(slot, 0).value)
    }

    /**
     * A stale table, column, label or parameter name must not override the live schema.
     * Check equivalence against the ordinary callback recorder and preserve the original
     * compiler nodes for the next query, including the caller's patch name.
     */
    @Test
    fun runtimeNamesSupersedeSpeculativeIdentifiers() {
        val wrong = SqlExpr.Binary(
            snapshotColumn("wrong_table", "wrong_id"),
            SqlBinaryOperator.GreaterThanEqual, SqlExpr.Parameter(SqlParameter.Named("wrong_key"))
        )
        val query = ReuseParent().selectGeneratedProjection<ReuseParent, ReuseParent, ReuseParent>(
            "name", physicalColumn("wrong_label", "wrong_column")
        ).bindWhere(wrong, "id", 13, null)
            .bindOrder(order.copy(expr = snapshotColumn(null, "wrong_id")), "id")
        val fields: ToSelect<ReuseParent, Any?> = { compiledProjectField(this, it, "name", "p") }
        val filter: ToFilter<ReuseParent, Boolean?> = {
            compiledFieldFilter(this, "p_filter", SqlBinaryOperator.GreaterThanEqual, compiledColumn(it, "id"), 13)
        }
        val sort: ToSort<ReuseParent, Any?> = { compiledSortColumn(this, it, "id", "asc", "p_order", 1L) }
        val ordinary = ReuseParent().select(fields).where(filter).orderBy(sort)
        assertEquals(ordinary.toSqlQuery(wrapper), query.toSqlQuery(wrapper))
        assertEquals(13, query.toSqlQueryPlan(wrapper).parameters["idMin"])
        query.patch("idMin" to 15)
        assertEquals(15, query.toSqlQueryPlan(wrapper).parameters["idMin"])
        assertEquals("wrong_table", (wrong.left as SqlExpr.Column).tableName)
        assertEquals(SqlParameter.Named("wrong_key"), (wrong.right as SqlExpr.Parameter).parameter)
    }

    /** A slot collision changes only the current occurrence, even across repeated range clauses. */
    @Test
    fun duplicateSiteRebasesLocallyAcrossPairs() {
        val low = test.copy(operator = SqlBinaryOperator.GreaterThanEqual)
        val high = test.copy(operator = SqlBinaryOperator.LessThan)
        val pair = SqlExpr.Binary(low, SqlBinaryOperator.And, high)
        val query = projected().bindWhere(pair, "id", 1, intType, "id", 9)
        val first = query.context.where as SqlExpr.Binary
        assertSame(low, first.left)
        assertNotSame(high, first.right)
        query.bindWhere(pair, "id", 3, intType, "id", 7)
        val values = query.build(wrapper).atomicTask.paramMap.values.toList()
        assertEquals(listOf<Any?>(1, 9, 3, 7), values)
        assertSame(slot, (high.right as SqlExpr.Parameter).parameter)
    }

    /** A failed second descriptor lookup cannot publish the first half of a predicate. */
    @Test
    fun failedReadLeavesNothingBehind() {
        val query = projected()
        val pair = SqlExpr.Binary(test, SqlBinaryOperator.Or, test)
        assertFailsWith<NoSuchElementException> {
            query.bindWhere(pair, "id", 4, intType, "missing", 5)
        }
        assertNull(query.context.slotScope)
        assertNull(query.context.where)
    }

    /** Even a nominally matching name must not retain a mutable list of identifier parts. */
    @Test
    fun liveIdentifierPartsAreDetachedOnBinding() {
        val parts = mutableListOf("id")
        val mutable = SqlExpr.Column("reuse_parent", "id", identifier = SqlIdentifier(parts))
        val query = projected().bindWhere(test.copy(left = mutable), "id", 8, intType)
        parts[0] = "changed"
        assertEquals(test, query.context.where)
    }

    /** Applying the AST through a DTO wrapper must retain its exact mapper and source row. */
    @Test
    fun constructorClauseRetainsItsOwnMapper() {
        val dto = ReuseParent().select { BoundRow(it.id, it.name) }
        assertSame(dto, dto.bindWhere(test, "id", 6, intType).bindOrder(order, "id"))
        val task = dto.build(wrapper).atomicTask
        assertEquals(typeOf<BoundRow>(), task.targetType)
        assertEquals(listOf<Any?>(6), task.paramMap.values.toList())
    }
}
