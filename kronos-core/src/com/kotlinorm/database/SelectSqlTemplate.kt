/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import kotlin.concurrent.Volatile

private val selectTemplates = SelectSqlTemplates()

private const val MAX_COLUMNS = 128
private const val MAX_ORDERINGS = 16
private const val MAX_PREDICATE_DEPTH = 6
private const val MAX_SQL_LENGTH = 16384
private const val MAX_NAME_LENGTH = 256

// Custom quoting strings belong to the caller. Only retain built-in dialect configurations.
private val templateDialects = setOf(
    SqlDialect.Standard, SqlDialect.H2, SqlDialect.MySql, SqlDialect.PostgreSql,
    SqlDialect.SQLite, SqlDialect.Oracle, SqlDialect.SqlServer
)

internal fun SqlStatement.renderWithDefaultContext(dialect: SqlDialect, values: Map<String, Any?>): RenderedSql =
    if (this is SqlQuery.Select) selectTemplates.render(this, dialect, values)
    else toRenderedSql(SqlRenderContext(dialect, values))

/** A single immutable entry bounds retention. Concurrent misses can only displace a previous hit. */
internal class SelectSqlTemplates {
    @Volatile
    private var lastSelect: SelectSqlTemplate? = null

    /**
     * Reuse the default Core renderer's output only for a parameterized single-table read.
     * The public syntax API, custom planners, lowerers, validators and DDL literal inlining
     * never enter this cache. Core resolves the dialect and applies codecs on every call.
     */
    fun render(query: SqlQuery.Select, dialect: SqlDialect, values: Map<String, Any?>): RenderedSql {
        val previous = lastSelect
        if (previous != null && previous.matches(query, dialect)) return previous.bind(values)

        // Snapshot before binding. A user-supplied Map.get may edit the original AST.
        val snapshot = if (dialect in templateDialects) query.templateSnapshot() else null
        val source: SqlStatement = snapshot ?: query
        val rendered = source.toRenderedSql(SqlRenderContext(dialect, values))
        if (snapshot != null && rendered.sql.length <= MAX_SQL_LENGTH) {
            lastSelect = SelectSqlTemplate(snapshot, dialect, rendered)
        }
        return rendered
    }
}

/**
 * Store syntax only. Never keep the rendered parameter map, wrapper or field descriptors.
 * Copy occurrence names before returning the cold render because a caller can own that list.
 */
private class SelectSqlTemplate(
    private val query: SqlQuery.Select,
    private val dialect: SqlDialect,
    rendered: RenderedSql
) {
    private val sql = rendered.sql
    private val keys = rendered.parameters.keys.toList()
    private val names = buildList { addAll(rendered.parameterNames) }
    private val lists = buildSet { addAll(rendered.listParameterOccurrences) }

    fun matches(candidate: SqlQuery.Select, current: SqlDialect): Boolean =
        dialect == current && query == candidate

    /** Read each distinct parameter once, in the order the syntax renderer discovered it. */
    fun bind(values: Map<String, Any?>): RenderedSql =
        RenderedSql(sql, keys.associateWith { values[it] }, names, lists)
}

/**
 * Copy all nested collections reachable from a supported query. Data-class equality then
 * compares every alias, ordering, operator, parameter name and list marker on a hit.
 * Decline unsupported structure instead of dropping any part of the query from the key.
 */
private fun SqlQuery.Select.templateSnapshot(): SqlQuery.Select? {
    if (groupBy != null || having != null || window.isNotEmpty() || qualify != null) return null
    if (lock != null || limit != null || quantifier is SqlQuantifier.UnsafeCustom) return null
    if (select.size > MAX_COLUMNS || orderBy.size > MAX_ORDERINGS) return null
    val table = (from.singleOrNull() as? SqlTable.Ident)?.snapshot() ?: return null
    val predicate = where?.let { it.snapshotPredicate(MAX_PREDICATE_DEPTH) ?: return null }
    val columns = select.map { it.snapshotColumn() ?: return null }
    val ordering = orderBy.map { item ->
        item.copy(expr = item.expr.snapshotReference() ?: return null)
    }
    // Reconstructed simple names may differ from explicit structured identifiers.
    // In that case the ordinary renderer remains authoritative.
    val frozen = SqlQuery.Select(quantifier, columns, listOf(table), predicate, orderBy = ordering)
    return frozen.takeIf { it == this }
}

private fun String.isTemplateName(): Boolean =
    length in 1..MAX_NAME_LENGTH && all { it.isLetterOrDigit() || it == '_' || it == '@' }

private fun SqlIdentifier.simpleParts(): Boolean = parts.size in 1..3 && parts.all { it.isTemplateName() }

/** Column alias lists and temporal table expressions require normal statement rendering. */
private fun SqlTable.Ident.snapshot(): SqlTable.Ident? {
    if (periodForMode != null || matchRecognize != null || sample != null) return null
    if (!identifier.simpleParts()) return null
    val frozenAlias = alias?.let {
        if (!it.alias.isTemplateName()) return null
        SqlTableAlias(it.alias)
    }
    val frozenName = SqlIdentifier.of(identifier.parts)
    return SqlTable.Ident(frozenName.canonical, frozenAlias, identifier = frozenName)
}

/**
 * Retain the alias metadata used by dialect-specific quoting. Only accept a metadata
 * expression equal to the projected column, so no hidden literal or user AST is captured.
 */
private fun SqlSelectItem.snapshotColumn(): SqlSelectItem.Expr? {
    val item = this as? SqlSelectItem.Expr ?: return null
    if (item.alias?.isTemplateName() == false) return null
    val column = item.expr.snapshotReference() ?: return null
    val metadata = item.metadata?.let {
        if (!it.outputName.isTemplateName() || column != it.expression) return null
        val source = it.source?.let { origin ->
            if (!origin.columnName.isTemplateName() || origin.tableName?.isTemplateName() == false) return null
            SqlSelectItemSource(origin.tableName, origin.columnName)
        }
        it.copy(expression = column, source = source)
    }
    return item.copy(expr = column, metadata = metadata)
}

/** Reconstruct identifiers so even mutable part lists owned by the caller cannot escape. */
private fun SqlExpr.snapshotReference(): SqlExpr? = when (this) {
    is SqlExpr.Column -> if (columnName.isTemplateName() && tableName?.isTemplateName() != false) {
        SqlExpr.Column(tableName, columnName)
    } else null
    is SqlExpr.SourceColumn -> if (identifier.simpleParts() && qualifier?.simpleParts() != false) {
        SqlExpr.SourceColumn(SqlIdentifier.of(identifier.parts), qualifier?.let { SqlIdentifier.of(it.parts) })
    } else null
    else -> null
}

private fun SqlExpr.snapshotParameter(): SqlExpr.Parameter? {
    val placeholder = this as? SqlExpr.Parameter ?: return null
    val named = placeholder.parameter as? SqlParameter.Named ?: return null
    return placeholder.takeIf { named.name.isTemplateName() }
}

/**
 * Only built-in operators and placeholders may enter a shared predicate. Values, literal
 * SQL, custom tokens and subqueries take the ordinary route. Bound depth prevents copying
 * an arbitrarily large predicate on a miss.
 */
private fun SqlExpr.snapshotPredicate(depth: Int): SqlExpr? {
    if (depth == 0) return null
    return when (this) {
        is SqlExpr.Parameter -> snapshotParameter()
        is SqlExpr.Binary -> {
            if (operator is SqlBinaryOperator.UnsafeCustom) return null
            copy(
                left = left.snapshotPredicate(depth - 1) ?: return null,
                right = right.snapshotPredicate(depth - 1) ?: return null
            )
        }
        is SqlExpr.Between -> copy(
            expr = expr.snapshotReference() ?: return null,
            start = start.snapshotParameter() ?: return null,
            end = end.snapshotParameter() ?: return null
        )
        is SqlExpr.In -> snapshotMembership()
        else -> snapshotReference()
    }
}

/** The list's actual width belongs to the later JDBC binding, never to the template. */
private fun SqlExpr.In.snapshotMembership(): SqlExpr.In? {
    val values = `in` as? SqlInRightOperand.Values ?: return null
    val parameter = values.items.singleOrNull()?.snapshotParameter() ?: return null
    return copy(
        expr = expr.snapshotReference() ?: return null,
        `in` = SqlInRightOperand.Values(listOf(parameter))
    )
}
