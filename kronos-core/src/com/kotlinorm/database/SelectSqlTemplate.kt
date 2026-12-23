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
import com.kotlinorm.syntax.limit.SqlFetchMode
import com.kotlinorm.syntax.limit.SqlFetchUnit
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import kotlin.concurrent.Volatile

private val selectTemplates = SelectSqlTemplates()

// At most eight physical tables, even for a fully balanced binary JOIN tree.
private const val MAX_JOIN_DEPTH = 3
private const val MAX_MEMBERSHIP_PARAMETERS = 256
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

/** Two immutable templates keep alternating parent and child reads warm without a shared lock. */
internal class SelectSqlTemplates {
    @Volatile
    private var lastSelect: SelectSqlTemplate? = null

    @Volatile
    private var precedingSelect: SelectSqlTemplate? = null

    /**
     * Reuse the default Core renderer's output for physical tables and bounded JOINs.
     * The public syntax API, custom planners, lowerers, validators and DDL literal inlining
     * never enter this cache. Core resolves the dialect and applies codecs on every call.
     */
    fun render(query: SqlQuery.Select, dialect: SqlDialect, values: Map<String, Any?>): RenderedSql {
        val previous = lastSelect
        if (previous != null && previous.matches(query, dialect)) return previous.bind(values)

        // Do not promote hits. Concurrent parent/child readers never need to write
        // either slot once warm. Each candidate is checked in full even during replacement.
        val preceding = precedingSelect
        if (preceding != null && preceding.matches(query, dialect)) return preceding.bind(values)

        // Snapshot before binding. A user-supplied Map.get may edit the original AST.
        val snapshot = if (dialect in templateDialects) query.templateSnapshot() else null
        val source: SqlStatement = snapshot ?: query
        val rendered = source.toRenderedSql(SqlRenderContext(dialect, values))
        if (snapshot != null && rendered.sql.length <= MAX_SQL_LENGTH) {
            // A racing miss can evict a template, never change its parameter layout.
            precedingSelect = previous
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

    /** Compare from the frozen side so nested lists use indexed equality, even for caller-owned lists. */
    fun matches(candidate: SqlQuery.Select, current: SqlDialect): Boolean =
        dialect == current && query == candidate

    /** Read each distinct parameter once, in the order the syntax renderer discovered it. */
    fun bind(values: Map<String, Any?>): RenderedSql =
        RenderedSql(sql, keys.associateWith { values[it] }, names, lists)
}

/**
 * Ordinary list equality allocates iterators for both sides of every identifier, including
 * single-part column and table names. Compare by position on the private snapshot instead.
 * The surrounding data classes still check every property, including future additions.
 * Only pass newly created, privately owned lists. No caller list is retained.
 */
private class IndexedSnapshot<T>(private val items: List<T>) : AbstractList<T>(), RandomAccess {
    override val size: Int get() = items.size
    override fun get(index: Int): T = items[index]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*> || size != other.size) return false
        for (index in 0 until size) {
            if (items[index] != other[index]) return false
        }
        return true
    }

    override fun hashCode(): Int = items.hashCode()
}

private fun String.snapshotIdentifier(): SqlIdentifier = SqlIdentifier(IndexedSnapshot(listOf(this)))

private fun SqlIdentifier.snapshotIdentifier(): SqlIdentifier = SqlIdentifier(IndexedSnapshot(parts.toList()))

/**
 * Copy all nested collections reachable from a supported query. Data-class equality then
 * compares every alias, ordering, operator, parameter name and list marker on a hit.
 * Decline unsupported structure instead of dropping any part of the query from the key.
 */
private fun SqlQuery.Select.templateSnapshot(): SqlQuery.Select? {
    if (groupBy != null || having != null || window.isNotEmpty() || qualify != null) return null
    if (lock != null || quantifier is SqlQuantifier.UnsafeCustom) return null
    if (limit?.isFixedRowWindow() == false) return null
    if (select.size > MAX_COLUMNS || orderBy.size > MAX_ORDERINGS) return null
    val table = from.singleOrNull()?.snapshotSource(MAX_JOIN_DEPTH) ?: return null
    val predicate = where?.let { it.snapshotPredicate(MAX_PREDICATE_DEPTH) ?: return null }
    val columns = select.map { it.snapshotColumn() ?: return null }
    val ordering = orderBy.map { item ->
        item.copy(expr = item.expr.snapshotReference() ?: return null)
    }
    // Reconstructed simple names may differ from explicit structured identifiers.
    // In that case the ordinary renderer remains authoritative.
    val frozen = SqlQuery.Select(
        quantifier = quantifier,
        select = IndexedSnapshot(columns),
        from = IndexedSnapshot(listOf(table)),
        where = predicate,
        orderBy = IndexedSnapshot(ordering),
        // Retain both bounds in the key. A different page size or offset forces a fresh render.
        limit = limit
    )
    return frozen.takeIf { it == this }
}

/**
 * take() and skip() use immutable numeric literals. A bounded digit string can be
 * shared as part of the query shape, while an arbitrary expression may carry user
 * data or mutable syntax and must be rendered normally on each call.
 */
private fun SqlLimit.isFixedRowWindow(): Boolean {
    val rows = fetch ?: return false
    return rows.mode == SqlFetchMode.Only && rows.unit == SqlFetchUnit.RowCount &&
        rows.limit.isRowCount() && (offset?.isRowCount() != false)
}

/** Restrict numeric literals to the decimal width produced by the pagination API. */
private fun SqlExpr.isRowCount(): Boolean =
    this is SqlExpr.NumberLiteral && number.length in 1..19 && number.all { it in '0'..'9' }

private fun String.isTemplateName(): Boolean =
    length in 1..MAX_NAME_LENGTH && all { it.isLetterOrDigit() || it == '_' || it == '@' }

private fun SqlIdentifier.simpleParts(): Boolean = parts.size in 1..3 && parts.all { it.isTemplateName() }

/**
 * Snapshot a bounded tree of physical JOINs, keeping the exact nesting, aliases,
 * join kinds and ON expressions as part of the cache key. Neither a derived query
 * nor a custom join can be reduced to its table name. Decline the entire snapshot
 * if any operand or condition needs the general renderer.
 */
private fun SqlTable.snapshotSource(depth: Int): SqlTable? {
    if (this is SqlTable.Ident) return snapshot()
    if (this !is SqlTable.Join || depth == 0 || joinType is SqlJoinType.UnsafeCustom) return null
    // ON uses the same named placeholders and list markers as WHERE. A CROSS
    // JOIN can have no condition. USING has caller-owned column lists.
    val frozenCondition = when (val clause = condition) {
        null -> null
        is SqlJoinCondition.On -> SqlJoinCondition.On(clause.condition.snapshotPredicate(MAX_PREDICATE_DEPTH) ?: return null)
        is SqlJoinCondition.Using -> return null
    }
    return SqlTable.Join(
        left = left.snapshotSource(depth - 1) ?: return null,
        joinType = joinType,
        right = right.snapshotSource(depth - 1) ?: return null,
        condition = frozenCondition
    )
}

/** Column alias lists and temporal table expressions require normal statement rendering. */
private fun SqlTable.Ident.snapshot(): SqlTable.Ident? {
    if (periodForMode != null || matchRecognize != null || sample != null) return null
    if (!identifier.simpleParts()) return null
    val frozenAlias = alias?.let {
        if (!it.alias.isTemplateName() || !it.identifier.simpleParts()) return null
        SqlTableAlias(it.alias, identifier = it.alias.snapshotIdentifier(), columnIdentifiers = emptyList())
    }
    val frozenName = identifier.snapshotIdentifier()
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
            SqlSelectItemSource(
                tableName = origin.tableName,
                columnName = origin.columnName,
                qualifier = origin.tableName?.snapshotIdentifier(),
                identifier = origin.columnName.snapshotIdentifier()
            )
        }
        it.copy(expression = column, source = source)
    }
    return item.copy(expr = column, metadata = metadata)
}

/**
 * Reconstruct identifiers so mutable part lists owned by the caller cannot escape.
 * Ordinary columns must match their declared table and column spellings. Source references
 * have no separate spellings, so copy their complete identifier parts instead.
 */
private fun SqlExpr.snapshotReference(): SqlExpr? = when (this) {
    is SqlExpr.Column -> if (columnName.isTemplateName() && tableName?.isTemplateName() != false) {
        SqlExpr.Column(
            tableName = tableName,
            columnName = columnName,
            qualifier = tableName?.snapshotIdentifier(),
            identifier = columnName.snapshotIdentifier()
        )
    } else null
    is SqlExpr.SourceColumn -> if (identifier.simpleParts() && qualifier?.simpleParts() != false) {
        SqlExpr.SourceColumn(identifier.snapshotIdentifier(), qualifier?.snapshotIdentifier())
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

/**
 * A cascade binds one named placeholder per parent key. Freeze their order, count and
 * expansion flags, never the parent values. A single expanding parameter still leaves
 * the collection size to JDBC. Larger lists use the unrestricted syntax renderer.
 */
private fun SqlExpr.In.snapshotMembership(): SqlExpr.In? {
    val values = `in` as? SqlInRightOperand.Values ?: return null
    if (values.items.size !in 1..MAX_MEMBERSHIP_PARAMETERS) return null
    val parameters = values.items.map { it.snapshotParameter() ?: return null }
    return copy(
        expr = expr.snapshotReference() ?: return null,
        `in` = SqlInRightOperand.Values(IndexedSnapshot(parameters))
    )
}
