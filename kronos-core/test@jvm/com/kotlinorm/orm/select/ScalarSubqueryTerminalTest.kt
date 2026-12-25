/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.expr.SqlWindowItem
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSetOperator
import com.kotlinorm.syntax.statement.SqlWithItem
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class ScalarSubqueryTerminalTest : MysqlTestBase() {
    private val sourceId = SqlExpr.Column("orders", "user_id")
    private val outputId = SqlExpr.Column("q", "userId")
    private val source = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(sourceId, "userId")),
        from = listOf(SqlTable.Ident("orders")),
        orderBy = listOf(SqlOrderingItem(sourceId, SqlOrdering.Desc))
    )
    private val filter = SqlExpr.Binary(outputId, SqlBinaryOperator.GreaterThan, SqlExpr.NumberLiteral("7"))

    private fun derived(inner: SqlQuery, predicate: SqlExpr? = filter) = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(outputId)),
        from = listOf(SqlTable.Subquery(query = inner, alias = SqlTableAlias("q"))),
        where = predicate
    )

    /**
     * The projection refers to a user in the surrounding query. Introducing a derived
     * table between the two scopes would hide that reference on H2. Both the correlation
     * and the find predicate must be applied before the single-row bound.
     */
    @Test
    fun `correlated find keeps both predicates in the same ordered query block`() {
        val query = SubqueryUser().select { user ->
            [
                user.id,
                SubqueryOrder().select { it.status }.where { it.userId == user.id }
                    .orderByDesc { it.status }.find { it.status == 9 } to "topStatus"
            ]
        }
        // Inspect the SQL tree without executing either query.
        val outer = assertIs<SqlQuery.Select>(query.toSqlQuery())
        val item = assertIs<SqlSelectItem.Expr>(outer.select.last())
        val inner = assertIs<SqlQuery.Select>(assertIs<SqlExpr.Subquery>(item.expr).query)
        assertIs<SqlTable.Ident>(inner.from.single())
        assertEquals(SqlBinaryOperator.And, assertIs<SqlExpr.Binary>(inner.where).operator)
        assertEquals(SqlOrdering.Desc, inner.orderBy.single().ordering)
        assertEquals(SqlLimit.limit(1), inner.limit)
        assertEquals(listOf(9), query.build().atomicTask.paramMap.values.toList())
    }

    @Test
    fun `find substitutes a projected alias without changing the reusable source`() {
        val expected = source.copy(where = filter.copy(left = sourceId), limit = SqlLimit.limit(1))
        assertEquals(expected, ScalarSubqueryTerminal.FIND.applyTo(derived(source)))
        assertEquals(source.copy(limit = SqlLimit.limit(1)), ScalarSubqueryTerminal.FIND.applyTo(derived(source, null)))
        assertSame(source, ScalarSubqueryTerminal.NONE.applyTo(source))
        assertEquals(null, source.limit)
        assertEquals(null, source.where)
    }

    /**
     * Moving an outer filter through a page, group, window, distinct selection or lock
     * changes the candidate rows or the scope of the lock. Keep those original operations
     * intact and put the first-row bound on the outer query only.
     */
    @Test
    fun `find leaves row shaping operations inside the derived source`() {
        val window = SqlWindowItem(SqlIdentifier.of("w"), SqlWindow(orderBy = source.orderBy))
        val innerQueries = listOf(
            source.copy(limit = SqlLimit.limit(4, 2)),
            source.copy(groupBy = SqlGroup(items = listOf(SqlGroupingItem.Expr(sourceId)))),
            source.copy(having = filter.copy(left = sourceId)),
            source.copy(window = listOf(window)),
            source.copy(qualify = filter.copy(left = sourceId)),
            source.copy(quantifier = SqlQuantifier.Distinct),
            source.copy(lock = SqlLock.Update()),
            source.copy(select = listOf(SqlSelectItem.Expr(SqlExpr.NumberLiteral("1"), "userId"))),
            SqlQuery.Set(source, SqlSetOperator.Union(), source)
        )
        // Equality on the entire tree catches a filter that moved across the boundary.
        for (inner in innerQueries) assertOuterLimitOnly(derived(inner))
    }

    @Test
    fun `find does not rewrite references owned by other scopes`() {
        assertOuterLimitOnly(derived(source, filter.copy(left = SqlExpr.Column("other", "userId"))))
        assertOuterLimitOnly(derived(source, filter.copy(left = SqlExpr.Column("q", "unknown"))))
        assertOuterLimitOnly(derived(source, filter.copy(right = SqlExpr.Subquery(source))))
    }

    private fun assertOuterLimitOnly(query: SqlQuery.Select) {
        assertEquals(query.copy(limit = SqlLimit.limit(1)), ScalarSubqueryTerminal.FIND.applyTo(query))
    }

    @Test
    fun `firstOrNull bounds the combined set without reopening an empty branch`() {
        val empty = source.copy(limit = SqlLimit.limit(0, 2))
        val set = SqlQuery.Set(empty, SqlSetOperator.Union(SqlQuantifier.All), source, limit = SqlLimit.limit(5, 3))
        val terminal = ScalarSubqueryTerminal.FIRST_OR_NULL
        assertEquals(empty, terminal.applyTo(empty))
        assertEquals(set.copy(limit = SqlLimit.limit(1, 3)), terminal.applyTo(set))
    }

    @Test
    fun `firstOrNull preserves all rows in the common table and bounds only its consumer`() {
        val values = SqlQuery.Values(listOf(listOf(SqlExpr.NumberLiteral("1")), listOf(SqlExpr.NumberLiteral("2"))))
        val terminal = ScalarSubqueryTerminal.FIRST_OR_NULL
        val query = SqlQuery.With(withItems = listOf(SqlWithItem("orders", listOf("user_id"), values)), query = source)
        assertEquals(query.copy(query = source.copy(limit = SqlLimit.limit(1))), terminal.applyTo(query))
        assertEquals(values.copy(values = listOf(values.values.first())), terminal.applyTo(values))
    }

    /**
     * An outer projection must not consume or modify the reusable inner query.
     * Both the snapshot and the materialized SQL should keep its offset while
     * tightening the original five-row window to a single row.
     */
    @Test
    fun `firstOrNull in a projection bounds the nested query only`() {
        val source = SubqueryOrder().select { it.userId }.skip(3).take(5)
        val original = source.toSqlQuery()
        val query = SubqueryUser().select { [it.name, source.firstOrNull() to "owner"] }

        // Exercise both construction and parameter materialization paths.
        val statement = assertIs<SqlQuery.Select>(query.build().atomicTask.statement)
        val item = assertIs<SqlSelectItem.Expr>(statement.select.last())
        val nested = assertIs<SqlQuery.Select>(assertIs<SqlExpr.Subquery>(item.expr).query)
        assertEquals(SqlLimit.limit(1, 3), nested.limit)
        assertEquals(null, statement.limit)
        assertEquals(original, source.toSqlQuery())
    }
}
