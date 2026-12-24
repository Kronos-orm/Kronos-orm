/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.statement.SqlDdlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.validate.SqlValidationDiagnostic

interface SqlRenderer {
    fun renderStatement(statement: SqlStatement): String
    fun renderQuery(query: SqlQuery): String
    fun renderExpr(expr: SqlExpr): String
    fun renderPredicate(expr: SqlExpr): String
    fun renderTable(table: SqlTable): String
}

interface SqlPrinter : SqlRenderer

fun sqlRenderer(dialect: SqlDialect = SqlDialect.Standard): SqlRenderer = when (dialect.family) {
    SqlDialectFamily.Standard -> StandardSqlRenderer(dialect)
    SqlDialectFamily.MySql -> MysqlSqlRenderer(standardEscapeStrings = dialect.standardEscapeStrings)
    SqlDialectFamily.PostgreSql -> PostgresqlSqlRenderer()
    SqlDialectFamily.SQLite -> SqliteSqlRenderer()
    SqlDialectFamily.H2 -> H2SqlRenderer()
    SqlDialectFamily.Oracle -> OracleSqlRenderer()
    SqlDialectFamily.SqlServer -> SqlServerSqlRenderer()
}

fun SqlStatement.toSql(dialect: SqlDialect = SqlDialect.Standard): String =
    sqlRenderer(dialect).renderStatement(this)

fun SqlStatement.toSql(context: SqlRenderContext): String =
    toRenderedSql(context).sql

fun SqlStatement.toRenderedSql(context: SqlRenderContext = SqlRenderContext()): RenderedSql {
    val lowered = context.lowerer.lowerStatement(this, context.dialect)
    val statement = context.validatedStatement(lowered).prepareForRendering(context)
    return sqlRenderer(context.dialect).renderPrepared(statement, context)
}

/** All built-in dialects write their final parameter layout as they render the statement. */
private fun SqlRenderer.renderPrepared(statement: SqlStatement, context: SqlRenderContext): RenderedSql =
    if (this is StandardSqlRenderer) renderStatementWithMetadata(statement, context)
    else renderedSql(renderStatement(statement), context, statement)

/**
 * For a single render the identity planner would only wrap the lowered statement in a list.
 * Invoke the configured validator directly in that case. Custom plans still validate every
 * statement and report diagnostics before rejecting an unexpected statement count.
 */
private fun SqlRenderContext.validatedStatement(lowered: SqlStatement): SqlStatement {
    if (planner === SqlDialectPlanner.None) {
        throwOnDialectErrors(this, validator.validate(lowered, dialect))
        return lowered
    }
    val plan = planner.plan(lowered, dialect)
    plan.validatedDiagnostics(this)
    if (plan.statements.size != 1) throw MultiStatementSqlPlanException(plan.statements.size)
    return plan.statements.single()
}

/** Batch diagnostics include planner warnings first and validator results in statement order. */
private fun SqlPlan.validatedDiagnostics(context: SqlRenderContext): List<SqlValidationDiagnostic> {
    val results = statements.flatMap { context.validator.validate(it, context.dialect) }
    val combined = if (diagnostics.isEmpty()) results else diagnostics + results
    throwOnDialectErrors(context, combined)
    return combined
}

private fun SqlStatement.prepareForRendering(context: SqlRenderContext): SqlStatement {
    if (context.dialect.family != SqlDialectFamily.Oracle || this !is SqlDdlStatement.CreateTableAsSelect) {
        return this
    }
    val inliner = object : SqlNodeRewriter {
        override fun rewriteExpr(expr: SqlExpr): SqlExpr {
            val parameter = expr as? SqlExpr.Parameter ?: return super.rewriteExpr(expr)
            val name = (parameter.parameter as? SqlParameter.Named)?.name ?: return parameter
            require(context.parameterValues.containsKey(name)) {
                "Oracle CREATE TABLE AS SELECT parameter '$name' must be bound before rendering."
            }
            require(!parameter.expandAsList) {
                "Oracle CREATE TABLE AS SELECT does not support list parameter '$name'."
            }
            return oracleDdlLiteral(context.parameterValues[name], name)
        }
    }
    return copy(query = inliner.rewriteQuery(query))
}

/**
 * Lower and plan the batch once. Validate all statements before rendering any of them,
 * then collect the parameters of each prepared statement separately so occurrence indexes
 * start at zero for every entry, including statements with inlined Oracle DDL literals.
 */
@ExperimentalKronosSyntaxApi
fun SqlStatement.toRenderedSqlBatch(context: SqlRenderContext = SqlRenderContext()): RenderedSqlBatch {
    val lowered = context.lowerer.lowerStatement(this, context.dialect)
    val plan = context.planner.plan(lowered, context.dialect)
    val diagnostics = plan.validatedDiagnostics(context)
    val renderer = sqlRenderer(context.dialect)
    return RenderedSqlBatch(
        statements = plan.statements.map { plannedStatement ->
            val statement = plannedStatement.prepareForRendering(context)
            renderer.renderPrepared(statement, context)
        },
        diagnostics = diagnostics
    )
}

fun SqlQuery.toSql(dialect: SqlDialect = SqlDialect.Standard): String =
    sqlRenderer(dialect).renderQuery(this)

fun SqlQuery.toSql(context: SqlRenderContext): String =
    toRenderedSql(context).sql

fun SqlQuery.toRenderedSql(context: SqlRenderContext = SqlRenderContext()): RenderedSql {
    val lowered = context.lowerer.lowerQuery(this, context.dialect)
    val statement = context.validatedStatement(lowered)
    return sqlRenderer(context.dialect).renderPrepared(statement, context)
}

fun SqlExpr.toSql(dialect: SqlDialect = SqlDialect.Standard): String =
    sqlRenderer(dialect).renderExpr(this)

fun SqlExpr.toSql(context: SqlRenderContext): String =
    toRenderedSql(context).sql

fun SqlExpr.toRenderedSql(context: SqlRenderContext = SqlRenderContext()): RenderedSql {
    val lowered = context.lowerer.lowerExpr(this, context.dialect)
    val diagnostics = context.validator.validate(lowered, context.dialect)
    throwOnDialectErrors(context, diagnostics)
    val renderer = sqlRenderer(context.dialect)
    return if (renderer is StandardSqlRenderer) renderer.renderExprWithMetadata(lowered, context)
    else renderedSql(renderer.renderExpr(lowered), context, lowered)
}

fun SqlTable.toSql(dialect: SqlDialect = SqlDialect.Standard): String =
    sqlRenderer(dialect).renderTable(this)

fun SqlTable.toSql(context: SqlRenderContext): String =
    toRenderedSql(context).sql

fun SqlTable.toRenderedSql(context: SqlRenderContext = SqlRenderContext()): RenderedSql {
    val lowered = context.lowerer.lowerTable(this, context.dialect)
    val diagnostics = context.validator.validate(lowered, context.dialect)
    throwOnDialectErrors(context, diagnostics)
    val renderer = sqlRenderer(context.dialect)
    return if (renderer is StandardSqlRenderer) renderer.renderTableWithMetadata(lowered, context)
    else renderedSql(renderer.renderTable(lowered), context, lowered)
}

data class RenderedSqlBatch(
    val statements: List<RenderedSql>,
    val diagnostics: List<SqlValidationDiagnostic> = emptyList()
)

class MultiStatementSqlPlanException(
    val statementCount: Int
) : IllegalStateException("SQL plan produced $statementCount statements. Use toRenderedSqlBatch() for multi-statement plans.")
