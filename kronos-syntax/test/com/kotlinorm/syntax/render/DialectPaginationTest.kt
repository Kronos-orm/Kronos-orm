/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlFetch
import com.kotlinorm.syntax.limit.SqlFetchMode
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlNullsOrdering
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSetOperator
import kotlin.test.Test
import kotlin.test.assertEquals

class DialectPaginationTest {
    private val byId = listOf(SqlOrderingItem(col("id")))
    private val unionAll = SqlSetOperator.Union(SqlQuantifier.All)
    private val pair = SqlQuery.Set(row("1"), unionAll, row("2"))

    private fun row(value: String) = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(num(value))))

    @Test
    fun sqliteFlattensOnlyLeftAssociatedUnionAll() {
        val left = SqlQuery.Set(pair, unionAll, row("3"))
        val right = SqlQuery.Set(row("0"), unionAll, pair)
        assertEquals("SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3", left.toSql(SqlDialect.SQLite))
        assertEquals("SELECT 0 UNION ALL (SELECT 1 UNION ALL SELECT 2)", right.toSql(SqlDialect.SQLite))
        val mixed = left.copy(operator = SqlSetOperator.Except())
        assertEquals("(SELECT 1 UNION ALL SELECT 2) EXCEPT SELECT 3", mixed.toSql(SqlDialect.SQLite))
    }

    /** Each local clause belongs to the inner operand. Losing its scope would affect the third row. */
    @Test
    fun sqliteKeepsTheInnerSetScopeWhenFlatteningWouldChangeMeaning() {
        val outer = SqlQuery.Set(pair, unionAll, row("3"))
        val sorted = pair.copy(orderBy = listOf(SqlOrderingItem(num("1"))))
        val limited = pair.copy(limit = SqlLimit.limit(1))
        val prefix = "(SELECT 1 UNION ALL SELECT 2"
        assertEquals("$prefix ORDER BY 1 ASC) UNION ALL SELECT 3", outer.copy(left = sorted).toSql(SqlDialect.SQLite))
        assertEquals("$prefix LIMIT 1) UNION ALL SELECT 3", outer.copy(left = limited).toSql(SqlDialect.SQLite))
    }

    @Test
    fun sqliteRetainsNestedDistinctUnion() {
        val distinct = SqlSetOperator.Union()
        val rows = SqlQuery.Set(pair.copy(operator = distinct), distinct, row("3"))
        assertEquals("(SELECT 1 UNION SELECT 2) UNION SELECT 3", rows.toSql(SqlDialect.SQLite))
    }

    @Test
    fun postgresSwitchesFromLimitToFetchForTiedRows() {
        val page = SqlQuery.Select(orderBy = byId, limit = SqlLimit.limit(3, 5))
        val ties = SqlLimit(fetch = SqlFetch(num("3"), mode = SqlFetchMode.WithTies))
        val prefix = """SELECT * ORDER BY "id" ASC """
        assertEquals(prefix + "LIMIT 3 OFFSET 5", page.toSql(SqlDialect.PostgreSql))
        assertEquals(prefix + "OFFSET 5", page.copy(limit = SqlLimit(offset = num("5"))).toSql(SqlDialect.PostgreSql))
        assertEquals(prefix + "FETCH NEXT 3 ROWS WITH TIES", page.copy(limit = ties).toSql(SqlDialect.PostgreSql))
    }

    /**
     * A first page uses TOP after DISTINCT. An offset moves pagination after ORDER BY
     * and leaves the grouping clauses and bound predicates unchanged.
     */
    @Test
    fun sqlServerKeepsGroupedFiltersWhenPaging() {
        val query = SqlQuery.Select(
            quantifier = SqlQuantifier.Distinct,
            select = listOf(SqlSelectItem.Expr(col("id"))),
            from = listOf(table("ledger")),
            where = col("id").gt(named("min")),
            groupBy = SqlGroup(items = listOf(SqlGroupingItem.Expr(col("id")))),
            having = SqlExpr.CountAsteriskFunc().gt(num("1")),
            orderBy = byId,
            limit = SqlLimit.limit(2)
        )
        // Only the page boundary changes between the two SQL forms.
        val body = "[id] FROM [ledger] WHERE [id] > :min GROUP BY [id] HAVING COUNT(*) > 1 ORDER BY [id] ASC"
        assertEquals("SELECT DISTINCT TOP (2) $body", query.toSql(SqlDialect.SqlServer))
        val later = query.copy(limit = SqlLimit.limit(2, 4))
        assertEquals("SELECT DISTINCT $body OFFSET 4 ROWS FETCH NEXT 2 ROWS ONLY", later.toSql(SqlDialect.SqlServer))
        val tail = query.copy(limit = SqlLimit(offset = num("4")))
        assertEquals("SELECT DISTINCT $body OFFSET 4 ROWS", tail.toSql(SqlDialect.SqlServer))
    }

    @Test
    fun mysqlAndSqlServerRankNullsOnlyWhenTheRequestedOrderRequiresIt() {
        for (dialect in listOf(SqlDialect.MySql, SqlDialect.SqlServer)) {
            val field = col("score").toSql(dialect)
            val rank = "CASE WHEN $field IS NULL THEN 1 ELSE 0 END"
            assertEquals("$field ASC", order(dialect, null, SqlNullsOrdering.First))
            assertEquals("$field DESC", order(dialect, SqlOrdering.Desc, SqlNullsOrdering.Last))
            assertEquals("$rank ASC, $field ASC", order(dialect, null, SqlNullsOrdering.Last))
            assertEquals("$rank DESC, $field DESC", order(dialect, SqlOrdering.Desc, SqlNullsOrdering.First))
        }
    }

    private fun order(dialect: SqlDialect, direction: SqlOrdering?, nulls: SqlNullsOrdering): String =
        SqlQuery.Select(orderBy = listOf(SqlOrderingItem(col("score"), direction, nulls)))
            .toSql(dialect).removePrefix("SELECT * ORDER BY ")
}
