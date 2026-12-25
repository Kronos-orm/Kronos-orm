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

    /** Grouping and mixed key directions are read afresh even for one explicit field. */
    @Test
    fun scalarGroupingAndMultipleOrderKeysSurvivePlanning() {
        val context = SubqueryUser().select { it.name }.context
        val expr = SqlExpr.Column(columnName = "name")
        context.groupByItems = listOf(expr)
        context.orderByItems = listOf(
            SelectOrderItem.ExprItem(expr, SqlOrdering.Asc),
            SelectOrderItem.ExprItem(SqlExpr.NumberLiteral("1"), SqlOrdering.Desc)
        )
        val query = SelectPlanner(context).plan(NoneDataSourceWrapper).query as SqlQuery.Select
        assertEquals(1, query.groupBy?.items?.size)
        assertEquals(listOf(SqlOrdering.Asc, SqlOrdering.Desc), query.orderBy.map { it.ordering })
    }
}
