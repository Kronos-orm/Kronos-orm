/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.beans.dsl

import com.kotlinorm.beans.dsl.KTableForSelect.ProjectionItem.FieldItem
import com.kotlinorm.beans.dsl.KTableForSelect.ProjectionItem.SelectItemValue
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlQuantifiedComparisonOperator
import com.kotlinorm.syntax.expr.SqlSubqueryQuantifier
import com.kotlinorm.syntax.expr.SqlUnaryOperator
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class ScopedSourceBindingTest {
    private val source = SourceBinding(tableName = "orders", alias = "o")
    private val amount = SqlExpr.Column("orders", "amount")
    private val aliased = SqlExpr.Column("o", "amount")
    private val foreign = SqlExpr.Column("limits", "amount")

    /** The rendered projection and its alias metadata must point at the same rebound expression. */
    @Test
    fun windowProjectionRebindsMetadataAndLeavesOriginalTreeReusable() {
        val original = windowItem("orders")
        val rebound = source.bindProjectionItem(SelectItemValue(original))
        assertEquals(SelectItemValue(windowItem("o")), rebound)
        assertEquals(windowItem("orders"), original)
        assertSame(original, SourceBinding().bindSelectItem(original))
        val all = SqlSelectItem.Asterisk("orders")
        assertSame(all, source.bindSelectItem(all))
    }

    /** Build both the expected and input expressions with independent qualifier names. */
    private fun windowItem(table: String): SqlSelectItem.Expr {
        val value = SqlExpr.Column(table, "amount")
        val sum = SqlExpr.Function(
            SqlIdentifier.of("sum"),
            args = listOf(value),
            filter = SqlExpr.Binary(value, SqlBinaryOperator.GreaterThan, SqlExpr.NumberLiteral("0"))
        )
        val window = SqlWindow(
            partitionBy = listOf(SqlExpr.Column(table, "customer")),
            orderBy = listOf(SqlOrderingItem(SqlExpr.Column(table, "created"), SqlOrdering.Desc))
        )
        val expression = SqlExpr.Window(sum, window)
        val alias = SqlSelectItemAliasMetadata("total", expression, SqlSelectItemSourceScope.Window)
        return SqlSelectItem.Expr(expression, "total", alias)
    }

    /** ORDER BY in the arguments and WITHIN GROUP have separate child expression lists. */
    @Test
    fun aggregateOrderingRebindsOnlyLocalColumns() {
        val order = listOf(SqlOrderingItem(amount, SqlOrdering.Asc), SqlOrderingItem(foreign))
        val expected = listOf(SqlOrderingItem(aliased, SqlOrdering.Asc), SqlOrderingItem(foreign))
        val array = SqlExpr.Function(SqlIdentifier.of("array_agg"), args = listOf(amount), orderBy = order)
        val rank = SqlExpr.Function(SqlIdentifier.of("rank"), args = listOf(foreign), withinGroup = order)
        assertEquals(array.copy(args = listOf(aliased), orderBy = expected), source.bindExpr(array))
        assertEquals(rank.copy(withinGroup = expected), source.bindExpr(rank))
    }

    /** A nested query may use the same table name independently of its outer alias. */
    @Test
    fun subqueryPredicatesStopAtTheNestedQueryBoundary() {
        val child = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(amount)))
        val membership = SqlExpr.In(amount, SqlInRightOperand.Subquery(child), withNot = true)
        val quantified = SqlExpr.QuantifiedComparisonPredicate(
            amount, SqlQuantifiedComparisonOperator.GreaterThan, SqlSubqueryQuantifier.All, child
        )
        assertEquals(membership.copy(expr = aliased), source.bindExpr(membership))
        val rebound = assertIs<SqlExpr.QuantifiedComparisonPredicate>(source.bindExpr(quantified))
        assertEquals(aliased, rebound.expr)
        assertSame(child, rebound.query)
    }

    /** A shard can redirect one source without rewriting similarly named fields on a join partner. */
    @Test
    fun redirectedProjectionAndInListUseTheSameColumnOwnershipRules() {
        val shard = SourceBinding("orders_12", dynamicTableNames = setOf("orders"), sourceColumnNames = setOf("amount"))
        val physical = SqlExpr.Column("orders_12", "amount")
        val field = Field("amount", "amount", tableName = "orders")
        val projection = assertIs<FieldItem>(shard.bindProjectionItem(FieldItem(field, amount, "total")))
        assertEquals("orders_12", projection.field.tableName)
        assertEquals(physical, projection.expr)
        assertEquals("total", projection.outputName)
        assertEquals("orders", field.tableName)
        val other = SqlExpr.Column("orders", "external")
        fun membership(value: SqlExpr) = SqlExpr.Unary(
            SqlUnaryOperator.Not, SqlExpr.In(value, SqlInRightOperand.Values(listOf(value, foreign, other)))
        )
        assertEquals(membership(physical), shard.bindExpr(membership(amount)))
    }
}
