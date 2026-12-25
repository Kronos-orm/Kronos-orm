/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlReturning
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class DeleteSqlTemplateTest {
    private val id = SqlExpr.Column("events", "id")
    private val low = SqlExpr.Parameter(SqlParameter.Named("low"))
    private val high = SqlExpr.Parameter(SqlParameter.Named("high"))
    private val range = SqlDmlStatement.Delete(SqlTable.Ident("events"), SqlExpr.Between(id, low, high))
    private val dialect = SqlDialect.PostgreSql

    /** Check reuse independently of the process-wide cache and never share previous bound values. */
    @Test
    fun eachDeleteOwnsItsBounds() {
        val templates = DeleteSqlTemplates()
        val first = templates.render(range, dialect, mapOf("low" to 1, "high" to 3))
        val second = templates.render(range.copy(), dialect, mapOf("low" to 9, "high" to 21))
        assertSame(first.sql, second.sql)
        assertEquals(listOf<Any?>(1, 3), first.orderedParameters)
        assertEquals(listOf<Any?>(9, 21), second.orderedParameters)
    }

    /**
     * A cached range must never override a changed condition, table, returning list or dialect.
     * Compare each generated statement and parameter layout with the unrestricted renderer.
     */
    @Test
    fun changesToDeleteShapeNeverReuseOldSql() {
        val templates = DeleteSqlTemplates()
        val bindings = mapOf("low" to 1, "high" to 3)
        templates.render(range, dialect, bindings)
        val changes = listOf(
            range.copy(where = SqlExpr.Binary(id, SqlBinaryOperator.Equal, low)),
            range.copy(table = SqlTable.Ident("events_archive"), where = SqlExpr.Binary(
                SqlExpr.Column("events_archive", "id"), SqlBinaryOperator.Equal, high
            )),
            range.copy(returning = SqlReturning(listOf(SqlSelectItem.Expr(id)))),
            range.copy(where = null)
        )
        for (query in changes) {
            // A full-table DELETE has no previous bounds, an equality has exactly one.
            val expected = query.toRenderedSql(SqlRenderContext(dialect, bindings))
            assertEquals(expected, templates.render(query, dialect, bindings))
        }
        val mysql = SqlDialect.MySql
        assertEquals(range.toRenderedSql(SqlRenderContext(mysql, bindings)), templates.render(range, mysql, bindings))
    }
}
