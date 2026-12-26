/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScalarPlanRebindingTest : MysqlTestBase() {
    /**
     * A reusable scalar plan can acquire hidden cursor labels after the first build.
     * A count omits hidden labels and ordering. A separate distinct count keeps the visible field.
     */
    @Test
    fun cursorFieldsAreOnlyAddedToRowPlans() {
        val context = SubqueryUser().select { it.name }.context
        val id = context.allColumns.first { it.name == "id" }
        context.orderByItems = listOf(SelectOrderItem.FieldItem(id, SqlOrdering.Desc))
        val planner = SelectPlanner(context)
        val original = planner.plan(NoneDataSourceWrapper).query as SqlQuery.Select

        // Keep the original plan and rebuild the same context for both terminal operations.
        context.prepareCursorOrder()
        val fetch = planner.plan(NoneDataSourceWrapper).query as SqlQuery.Select
        val count = planner.planTotalCount(NoneDataSourceWrapper).query as SqlQuery.Select
        assertEquals(1, original.select.size)
        assertEquals(1, count.select.size)
        assertEquals(2, fetch.select.size)
        assertEquals(context.cursorValueLabel(id), (fetch.select.last() as SqlSelectItem.Expr).alias)
        assertEquals(SqlOrdering.Desc, fetch.orderBy.single().ordering)
        assertTrue(count.orderBy.isEmpty())

        // DISTINCT and cursor pagination are mutually exclusive.
        val distinct = SubqueryUser().select { it.name }.context
        distinct.distinct = true
        val distinctCount = SelectPlanner(distinct).planTotalCount(NoneDataSourceWrapper).query as SqlQuery.Select
        assertEquals(original.select, distinctCount.select)
    }

    /** A source discovered during correlation must not change another query sharing its static group. */
    @Test
    fun correlationReplacesOnlyTheGroupingOfTheQualifiedSource() {
        val first = SubqueryUser().select { it.name }.groupBy { it.name }.context
        val second = SubqueryUser().select { it.name }.context
        val original = checkNotNull(first.grouping)
        second.grouping = original
        first.qualifySource("nested")
        val before = original.items.single() as SqlGroupingItem.Expr
        val after = first.grouping!!.items.single() as SqlGroupingItem.Expr
        assertEquals(null, (before.item as SqlExpr.Column).tableName)
        assertEquals("nested", (after.item as SqlExpr.Column).tableName)
        assertTrue(second.grouping === original)
    }

    /**
     * A copy is only necessary when a key changes. Rebinding must visit duplicate keys
     * independently in source order, even when a later key changes the SQL source.
     */
    @Test
    fun groupingReusesStableKeysAndOnlyRebindsTheCurrentQuery() {
        val id = SqlGroupingItem.Expr(SqlExpr.Column(columnName = "id"))
        val name = SqlGroupingItem.Expr(SqlExpr.Column(columnName = "name"))
        val original = SqlGroup(items = listOf(id, name, id))
        assertTrue(original === original.mapGroupKeys { it })
        val seen = mutableListOf<SqlExpr>()
        val replacement = SqlExpr.Column("outer", "name")
        val changed = original.mapGroupKeys {
            seen.add(it)
            if (it === name.item) replacement else it
        }
        assertEquals(listOf(id.item, name.item, id.item), seen)
        assertEquals(listOf(id, SqlGroupingItem.Expr(replacement), id), changed.items)
        assertEquals(listOf(id, name, id), original.items)
    }

    /** Grouping and mixed key directions are read afresh even for one explicit field. */
    @Test
    fun scalarGroupingAndMultipleOrderKeysSurvivePlanning() {
        val context = SubqueryUser().select { it.name }.context
        val expr = SqlExpr.Column(columnName = "name")
        context.grouping = SqlGroup(items = listOf(SqlGroupingItem.Expr(expr)))
        context.orderByItems = listOf(
            SelectOrderItem.ExprItem(expr, SqlOrdering.Asc),
            SelectOrderItem.ExprItem(SqlExpr.NumberLiteral("1"), SqlOrdering.Desc)
        )
        val query = SelectPlanner(context).plan(NoneDataSourceWrapper).query as SqlQuery.Select
        assertEquals(1, query.groupBy?.items?.size)
        assertEquals(listOf(SqlOrdering.Asc, SqlOrdering.Desc), query.orderBy.map { it.ordering })
    }
}
