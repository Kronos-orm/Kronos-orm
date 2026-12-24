/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.syntax.table.SqlTable
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
