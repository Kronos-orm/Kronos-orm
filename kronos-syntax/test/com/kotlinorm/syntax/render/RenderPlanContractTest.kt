/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.validate.SqlValidationDiagnostic
import com.kotlinorm.syntax.validate.SqlValidationSeverity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RenderPlanContractTest {
    private val query = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(named("id"))))

    @Test
    fun aPlanCannotDiscardAllStatementsOrSilentlyDropTheSecondOne() {
        assertFailsWith<IllegalArgumentException> { SqlPlan(emptyList()) }
        val twice = SqlDialectPlanner { source, _ -> SqlPlan(listOf(source, source)) }
        val failure = assertFailsWith<MultiStatementSqlPlanException> {
            query.toRenderedSql(SqlRenderContext(planner = twice))
        }
        assertEquals(2, failure.statementCount)
    }

    /**
     * Planning a batch can expand one statement into multiple statements. Each child must
     * pass through the next planner, retaining the parent's warning before the children's.
     */
    @Test
    fun compositePlanningRetainsWarningsAndBindsEachStatementSeparately() {
        val remove = SqlDmlStatement.Delete(table("log"), where = col("key").eq(named("key")))
        val expand = SqlDialectPlanner { source, _ -> SqlPlan(listOf(source, remove), listOf(warning("expand"))) }
        val inspect = SqlDialectPlanner { source, _ ->
            SqlPlan.single(source, listOf(warning(if (source is SqlQuery) "read" else "delete")))
        }
        val context = SqlRenderContext(planner = SqlDialectPlanner.composite(expand, inspect), strictParameterBinding = true)
            .bind("id", null).bind("key", 7)
        // A bound null is present for strict binding purposes, unlike an omitted name.
        val batch = query.toRenderedSqlBatch(context)
        assertEquals(listOf("expand", "read", "delete"), batch.diagnostics.map { it.code })
        assertEquals(listOf("SELECT :id", "DELETE FROM \"log\" WHERE \"key\" = :key"), batch.statements.map { it.sql })
        assertEquals(listOf(mapOf("id" to null), mapOf("key" to 7)), batch.statements.map { it.parameters })
    }

    @Test
    fun queryLoweringCannotTurnAReadIntoAWrite() {
        val truncate = SqlDmlStatement.Truncate(table("log"))
        val replace = object : SqlDialectLowerer {
            override fun lowerStatement(statement: SqlStatement, dialect: SqlDialect): SqlStatement = truncate
        }
        val context = SqlRenderContext(lowerer = SqlDialectLowerer.composite(replace))
        assertEquals("SELECT :id", query.toSql(context))
        val statement: SqlStatement = query
        assertEquals("TRUNCATE TABLE \"log\"", statement.toSql(context))
    }

    /** Parameter positions are counted in the lowered tree and ignore positional placeholders. */
    @Test
    fun aTableFunctionBindsOnlyItsLoweredNamedArguments() {
        val rows = SqlTable.Func(name = "lookup", args = listOf(named("stale")))
        val args = listOf(named("key"), SqlExpr.Parameter(SqlParameter.Positional(1)), named("ids").copy(expandAsList = true))
        val lowerer = object : SqlDialectLowerer {
            override fun lowerTable(table: SqlTable, dialect: SqlDialect) = rows.copy(args = args)
        }
        val context = SqlRenderContext(lowerer = SqlDialectLowerer.composite(SqlDialectLowerer.None, lowerer))
            .bind("key", "row").bind("ids", listOf(2, 3))
        // The original :stale parameter must disappear before collecting the named slots.
        val rendered = rows.toRenderedSql(context)
        assertEquals("lookup(:key, ?, :ids)", rows.toSql(context))
        assertEquals(listOf("key", "ids"), rendered.parameterNames)
        assertEquals(setOf(1), rendered.listParameterOccurrences)
        assertEquals(listOf("row", listOf(2, 3)), rendered.orderedParameters)
    }

    @Test
    fun rawParametersAllowUnderscoresAndIgnoreNonNamePrefixes() {
        val raw = SqlExpr.UnsafeRaw("""f(:_key_1, :_key_1, a[1:2], ':text', "don't:bind", a[2:])""")
        val result = raw.toRenderedSql(SqlRenderContext(strictParameterBinding = true).bind("_key_1", 9))
        assertEquals(listOf("_key_1", "_key_1"), result.parameterNames)
        assertEquals(listOf(9, 9), result.orderedParameters)
    }

    private fun warning(code: String) = SqlValidationDiagnostic(code, code, SqlValidationSeverity.Warning)
}
