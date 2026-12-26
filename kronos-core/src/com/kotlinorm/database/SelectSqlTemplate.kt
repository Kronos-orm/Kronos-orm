/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.orm.select.SelectQueryCache
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlFetchMode
import com.kotlinorm.syntax.limit.SqlFetchUnit
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable

// At most eight physical tables, even for a fully balanced binary JOIN tree.
private const val MAX_JOIN_DEPTH = 3
private const val MAX_COLUMNS = 128
private const val MAX_ORDERINGS = 16

// Bound both the cost of a miss and the retained SQL text beyond the two hot entries.
internal const val SELECT_TEMPLATE_HISTORY_SIZE = 8

/** Cache physical queries, keeping both dialect and every rendered clause in the key. */
internal class SelectSqlTemplates : BoundedSqlTemplates<SqlQuery.Select>(SELECT_TEMPLATE_HISTORY_SIZE) {
    /** A planner-owned frozen SELECT is already safe to publish as the renderer key. */
    override fun SqlQuery.Select.templateSnapshot(): SqlQuery.Select? =
        if (SelectQueryCache.owns(this)) this else physicalSnapshot()
}

/**
 * Copy all nested collections reachable from a supported query. Data-class equality then
 * compares every alias, ordering, operator, parameter name and list marker on a hit.
 * Decline unsupported structure instead of dropping any part of the query from the key.
 */
internal fun SqlQuery.Select.physicalSnapshot(): SqlQuery.Select? {
    if (having != null || window.isNotEmpty() || qualify != null) return null
    if (lock != null || quantifier is SqlQuantifier.UnsafeCustom) return null
    if (limit?.isFixedRowWindow() == false) return null
    if (select.size > MAX_COLUMNS || orderBy.size > MAX_ORDERINGS) return null
    val table = from.singleOrNull()?.snapshotSource(MAX_JOIN_DEPTH) ?: return null
    val predicate = where?.let { it.snapshotPredicate() ?: return null }
    val grouping = groupBy?.let { it.snapshotGrouping() ?: return null }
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
        groupBy = grouping,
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
    this is SqlExpr.NumberLiteral && number.length in 1..MAX_ROW_COUNT_DIGITS && number.all { it in '0'..'9' }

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
        is SqlJoinCondition.On -> SqlJoinCondition.On(clause.condition.snapshotPredicate() ?: return null)
        is SqlJoinCondition.Using -> return null
    }
    return SqlTable.Join(
        left = left.snapshotSource(depth - 1) ?: return null,
        joinType = joinType,
        right = right.snapshotSource(depth - 1) ?: return null,
        condition = frozenCondition
    )
}

/**
 * Retain the alias metadata used by dialect-specific quoting. Only accept a metadata
 * expression equal to the projected column, so no hidden literal or user AST is captured.
 */
private fun SqlSelectItem.snapshotColumn(): SqlSelectItem.Expr? {
    val item = this as? SqlSelectItem.Expr ?: return null
    if (item.alias?.isTemplateName() == false) return null
    val column = item.expr.snapshotProjection() ?: return null
    val metadata = item.metadata?.let { it.snapshotFor(column) ?: return null }
    return if (column === item.expr && metadata === item.metadata) item
        else item.copy(expr = column, metadata = metadata)
}

/**
 * The alias and projection can be equal but come from separate mutable trees.
 * Share the alias only if both the expression and its origin are already frozen.
 */
private fun SqlSelectItemAliasMetadata.snapshotFor(column: SqlExpr): SqlSelectItemAliasMetadata? {
    if (!outputName.isTemplateName() || column != expression) return null
    val frozen = source?.let { it.snapshotOrigin() ?: return null }
    return if (column === expression && frozen === source) this else copy(expression = column, source = frozen)
}

/**
 * Preserve a planner-owned source label without trusting an equal caller-owned list.
 * In particular the origin and its projected expression can have separate identifiers.
 * Rebuild both parts when either is mutable. The full SELECT comparison rejects any
 * reconstructed spelling which would change how the dialect renders a reference.
 */
private fun SqlSelectItemSource.snapshotOrigin(): SqlSelectItemSource? {
    if (!columnName.isTemplateName() || tableName?.isTemplateName() == false) return null
    val table = tableName
    val frozenTable = if (table == null) qualifier == null else qualifier?.isFrozenLabel(table) == true
    if (frozenTable && identifier.isFrozenLabel(columnName)) return this
    return copy(
        qualifier = table?.snapshotIdentifier(),
        identifier = columnName.snapshotIdentifier()
    )
}

/**
 * Only ordinary grouping keys are immutable after rebuilding their identifiers.
 * Preserve the grouping order and duplicates. A CUBE, ROLLUP or GROUPING SETS
 * can own nested mutable lists, so leave it to the normal renderer.
 */
private fun SqlGroup.snapshotGrouping(): SqlGroup? {
    if (quantifier != null || items.size !in 1..MAX_COLUMNS) return null
    val keys = items.map { key ->
        val reference = (key as? SqlGroupingItem.Expr)?.item?.snapshotReference() ?: return null
        SqlGroupingItem.Expr(reference)
    }
    return SqlGroup(items = IndexedSnapshot(keys))
}

/**
 * A plain aggregate has either one column argument or, for COUNT(*), no arguments.
 * Rebuild the function from its built-in identity if any collections could belong to the caller.
 * The final statement equality check also guards the spelling of the function name.
 * Custom functions, filters, ordered aggregates and windows keep normal rendering.
 */
private fun SqlExpr.snapshotProjection(): SqlExpr? {
    if (this !is SqlExpr.Function) return snapshotReference()
    val builtin = builtinFunction ?: return null
    when (builtin) {
        SqlBuiltinFunction.Count -> if (args.size > 1) return null
        SqlBuiltinFunction.Sum, SqlBuiltinFunction.Average,
        SqlBuiltinFunction.Minimum, SqlBuiltinFunction.Maximum -> if (args.size != 1) return null
        else -> return null
    }
    // Reject modifiers before walking their arguments. None can be dropped from a template.
    if (filter != null || quantifier != null || orderBy.isNotEmpty() || withinGroup.isNotEmpty()) return null
    // Only the immutable empty lists and our detached label can survive by identity.
    // User collections that happen to be empty now must still be copied.
    if (args === emptyList<SqlExpr>() && orderBy === emptyList<SqlOrderingItem>() &&
        withinGroup === emptyList<SqlOrderingItem>() && name.isFrozenLabel(builtin.standardSqlName)
    ) return this
    val columns = if (args.isEmpty()) emptyList() else listOf(args[0].snapshotReference() ?: return null)
    return SqlExpr.Function(builtin.standardSqlName.snapshotIdentifier(), args = columns, builtinFunction = builtin)
}

private const val MAX_ROW_COUNT_DIGITS = 19
