/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.limit.SqlFetch
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSetOperator
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.token.SqlUnsafeToken
import kotlin.test.Test
import kotlin.test.assertEquals

class SqlParameterLayoutTest {
    /** A descending slot id models independent scopes imported in reverse order. */
    private fun slot(id: Int) = SqlParameter.SlotRef("layout", id)

    private fun parameter(id: Int, list: Boolean = false) = SqlExpr.Parameter(slot(id), expandAsList = list)

    private fun name(id: Int) = slot(id).renderedBoundName(0)

    /** Compare lexical order with the actual source slots, including non-slot names in the SQL. */
    private fun RenderedSql.assertLayout(ids: List<Int>, lists: Set<Int> = emptySet()) {
        assertEquals(true, parameterLayoutComplete)
        assertEquals(SqlRenderedParameterScanner.collectNamedParameters(sql), parameterNames)
        assertEquals(ids.map { RenderedSqlSlotOccurrence(name(it), slot(it), 0) }, slotOccurrences)
        assertEquals(lists, listParameterOccurrences)
    }

    /**
     * The right UNION branch was allocated first. The renderer must still emit placeholders
     * from left to right, including JOIN ON, the IN list and HAVING before the final ORDER BY.
     */
    @Test
    fun reverseScopeIdsFollowSelectJoinHavingAndUnionOrder() {
        val right = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(parameter(1))))
        val join = SqlTable.Join(
            table("orders"), SqlJoinType.Inner, table("users"),
            SqlJoinCondition.On(col("user_id").eq(parameter(4)))
        )
        val left = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(parameter(5))),
            from = listOf(join),
            where = SqlExpr.In(named("key"), SqlInRightOperand.Values(listOf(parameter(3, list = true)))),
            having = col("total").gt(parameter(2))
        )
        val query = SqlQuery.Set(left, SqlSetOperator.Union(), right, orderBy = listOf(SqlOrderingItem(parameter(0))))
        val result = query.toRenderedSql(SqlRenderContext().bind("key", 17))
        assertEquals(
            "(SELECT :${name(5)} FROM \"orders\" INNER JOIN \"users\" ON \"user_id\" = :${name(4)} " +
                "WHERE :key IN (:${name(3)}) HAVING \"total\" > :${name(2)}) UNION (SELECT :${name(1)}) ORDER BY :${name(0)} ASC",
            result.sql
        )
        result.assertLayout(listOf(5, 4, 3, 2, 1, 0), setOf(3))
        assertEquals(mapOf("key" to 17), result.parameters)
    }

    /** SQL Server TOP appears before projection. MySQL LIMIT follows the predicate. */
    @Test
    fun sameTreeFollowsThePhysicalPaginationOrderOfEachDialect() {
        val query = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(parameter(2))),
            where = col("id").eq(parameter(1)),
            limit = SqlLimit(fetch = SqlFetch(parameter(0)))
        )
        val top = query.toRenderedSql(SqlRenderContext(SqlDialect.SqlServer))
        val limit = query.toRenderedSql(SqlRenderContext(SqlDialect.MySql))
        assertEquals("SELECT TOP (:${name(0)}) :${name(2)} WHERE [id] = :${name(1)}", top.sql)
        assertEquals("SELECT :${name(2)} WHERE `id` = :${name(1)} LIMIT :${name(0)}", limit.sql)
        top.assertLayout(listOf(0, 2, 1))
        limit.assertLayout(listOf(2, 1, 0))
    }

    /** The assignment subquery precedes the outer WHERE even when its scope was added last. */
    @Test
    fun updateAndInsertSelectKeepNestedBindingsInSqlOrder() {
        val source = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(parameter(2))),
            where = col("rank").eq(parameter(1))
        )
        val update = SqlDmlStatement.Update(
            table("results"), listOf(set("score", SqlExpr.Subquery(source))), col("id").eq(parameter(0))
        ).toRenderedSql()
        val insert = SqlDmlStatement.Insert(
            table("results"), cols("score"), SqlInsertMode.Subquery(source)
        ).toRenderedSql()
        val sql = "SELECT :${name(2)} WHERE \"rank\" = :${name(1)}"
        assertEquals("UPDATE \"results\" SET \"score\" = ($sql) WHERE \"id\" = :${name(0)}", update.sql)
        assertEquals("INSERT INTO \"results\" (\"score\") $sql", insert.sql)
        update.assertLayout(listOf(2, 1, 0))
        insert.assertLayout(listOf(2, 1))
    }

    /** An operator can emit placeholders of its own before the right operand. */
    @Test
    fun customOperatorAndNestedMembershipEmitInTextualOrder() {
        val operator = SqlBinaryOperator.UnsafeCustom(
            listOf(SqlUnsafeToken.Text("BETWEEN"), SqlUnsafeToken.Expr(parameter(1)), SqlUnsafeToken.Text("AND"))
        )
        val custom = SqlExpr.Binary(parameter(2), operator, parameter(0)).toRenderedSql()
        assertEquals(":${name(2)} BETWEEN :${name(1)} AND :${name(0)}", custom.sql)
        assertEquals(listOf(name(2), name(1), name(0)), custom.parameterNames)
        assertEquals(false, custom.parameterLayoutComplete)

        val subquery = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(parameter(0))))
        val nested = SqlExpr.In(parameter(1), SqlInRightOperand.Subquery(subquery)).toRenderedSql()
        assertEquals(":${name(1)} IN (SELECT :${name(0)})", nested.sql)
        nested.assertLayout(listOf(1, 0))
    }

    /** Identifier and literal delimiters must also be respected during collision repair. */
    @Test
    fun rawDialectLiteralsAreOpaqueDuringSlotRenaming() {
        val user = name(0)
        val cases = listOf(
            SqlDialect.SqlServer to "[quoted]]:$user]",
            SqlDialect.MySql to "'it\\'s :$user'",
            SqlDialect.PostgreSql to "\$tag\$:$user\$tag\$"
        )
        for ((dialect, literal) in cases) {
            val query = SqlQuery.Select(
                select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw(literal)), SqlSelectItem.Expr(parameter(0)))
            )
            val result = query.toRenderedSql(SqlRenderContext(dialect, mapOf(user to 5), strictParameterBinding = true))
            assertEquals("SELECT $literal, :${user}_1", result.sql)
            assertEquals(listOf("${user}_1"), result.parameterNames)
            assertEquals(emptyMap<String, Any?>(), result.parameters)
            assertEquals(false, result.parameterLayoutComplete)
        }
    }

    /** Shared JDBC and Syntax scanning must skip comments, but leave array parameters visible. */
    @Test
    fun rawCommentsAndArraySubscriptsPreserveOnlyLiveParameters() {
        val pg = "a[1:2] + ARRAY[:item] /* outer /* :x */ :hidden */ + :tail::int"
        val mysql = "1 # :hidden\r\n + :tail -- :hidden\r + :item"
        val context = SqlRenderContext(parameterValues = mapOf("item" to 3, "tail" to 4), strictParameterBinding = true)
        val postgresResult = SqlExpr.UnsafeRaw(pg).toRenderedSql(context.copy(dialect = SqlDialect.PostgreSql))
        val mysqlResult = SqlExpr.UnsafeRaw(mysql).toRenderedSql(context.copy(dialect = SqlDialect.MySql))
        assertEquals(listOf("item", "tail"), postgresResult.parameterNames)
        assertEquals(listOf("tail", "item"), mysqlResult.parameterNames)

        // Without dialect metadata, only skip brackets that look like delimited identifiers.
        assertEquals(5, sqlQuotedEnd("[a:b]", 0))
        assertEquals(1, sqlQuotedEnd("a[:item]", 1))
        assertEquals(0, sqlQuotedEnd("\$1", 0))
    }
}
