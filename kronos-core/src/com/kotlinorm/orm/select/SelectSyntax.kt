/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.database.snapshotIdentifier
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.sql.totalCountSelectItem
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias

/** Count planning only needs an immutable constant when the original projection is dispensable. */
internal val countProjection = listOf(totalCountSelectItem())

/**
 * Share physical FROM leaves across fresh single-table and joined queries. A database and
 * a table remain distinct identifier parts even if either contains a dot. A database plus
 * an alias needs three independent strings, so leave that less common shape uncached.
 */
internal fun physicalTable(database: String?, name: String, alias: String?): SqlTable.Ident {
    if (database == null) {
        return CompiledSqlAstCache.getOrBuildNamed("physicalTable", 0L, alias, name) { qualifier, table ->
            SqlTable.Ident(table, qualifier?.let(::SqlTableAlias), identifier = table.snapshotIdentifier())
        }
    }
    if (alias == null) {
        return CompiledSqlAstCache.getOrBuildNamed("physicalTable", 1L, database, name) { schema, table ->
            SqlTable.Ident("$schema.$table", identifier = SqlIdentifier.of(requireNotNull(schema), table))
        }
    }
    return SqlTable.Ident("$database.$name", SqlTableAlias(alias), identifier = SqlIdentifier.of(database, name))
}

/** Only rebuild a column from strings when its identifiers have exactly the default boundaries. */
internal fun SqlExpr.Column.hasSimpleIdentifiers(): Boolean =
    identifier.parts.size == 1 && identifier.last == columnName &&
        if (tableName == null) qualifier == null else qualifier?.let { it.parts.size == 1 && it.last == tableName } == true

/**
 * SelectContext stores expression keys only. Rebind them once in source order, retaining duplicate
 * keys and the original immutable group if all keys remain valid. A changed alias must affect
 * only the current query, even when the original group came from a compiler-owned static field.
 */
internal inline fun SqlGroup.mapGroupKeys(rewrite: (SqlExpr) -> SqlExpr): SqlGroup {
    for (index in items.indices) {
        val original = (items[index] as SqlGroupingItem.Expr).item
        val replacement = rewrite(original)
        if (replacement === original) continue
        if (items.size == 1) return copy(items = listOf(SqlGroupingItem.Expr(replacement)))

        // Do not re-evaluate earlier keys. Each bind can reserve parameters for a nested query.
        return copy(items = buildList(items.size) {
            for (before in 0 until index) add(items[before])
            add(SqlGroupingItem.Expr(replacement))
            for (after in index + 1 until items.size) {
                val key = items[after] as SqlGroupingItem.Expr
                val next = rewrite(key.item)
                add(if (next === key.item) key else SqlGroupingItem.Expr(next))
            }
        })
    }
    return this
}

/** Keep expressions with dynamic values or custom qualifiers out of the shared grouping cache. */
internal fun singleGroup(expr: SqlExpr): SqlGroup {
    if (expr !is SqlExpr.Column || !expr.hasSimpleIdentifiers()) {
        return SqlGroup(items = listOf(SqlGroupingItem.Expr(expr)))
    }
    return CompiledSqlAstCache.getOrBuildNamed("singleGroup", 0L, expr.tableName, expr.columnName) { table, name ->
        val column = snapshotColumn(table, name)
        SqlGroup(items = listOf(SqlGroupingItem.Expr(column)))
    }
}

/** Direction belongs to the ORDER BY node even when the same selector is reused in both orders. */
internal fun orderingItem(expr: SqlExpr, direction: SqlOrdering): SqlOrderingItem {
    if (expr !is SqlExpr.Column || !expr.hasSimpleIdentifiers()) return SqlOrderingItem(expr, direction)
    return CompiledSqlAstCache.getOrBuild("orderColumn", direction.ordinal.toLong(), expr.tableName, expr.columnName) {
        SqlOrderingItem(snapshotColumn(expr.tableName, expr.columnName), direction)
    }
}

/** Cache pagination literals by their exact numeric pair. A missing offset differs from OFFSET 0. */
internal fun pageLimit(size: Int, offset: Int? = null): SqlLimit {
    val shape = (size.toLong() shl Int.SIZE_BITS) or ((offset ?: -1).toLong() and PAGE_OFFSET_MASK)
    return CompiledSqlAstCache.getOrBuild("pageLimit", shape xor (shape ushr Int.SIZE_BITS), null, "") {
        SqlLimit.limit(size, offset)
    }
}

/**
 * A seek over one physical key can reuse its comparison across page requests. A renamed
 * parameter or a direction change selects a different entry. Nonstandard source columns
 * retain their original structured identifiers, including database-qualified aliases.
 */
internal fun cursorComparison(column: SqlExpr.Column, direction: SqlOrdering, parameter: String): SqlExpr.Binary {
    val operator = if (direction == SqlOrdering.Desc) SqlBinaryOperator.LessThan else SqlBinaryOperator.GreaterThan
    if (column.tableName != null || !column.hasSimpleIdentifiers()) {
        return SqlExpr.Binary(column, operator, SqlExpr.Parameter(SqlParameter.Named(parameter)))
    }
    return CompiledSqlAstCache.getOrBuild("cursorColumn", direction.ordinal.toLong(), parameter, column.columnName) {
        val key = snapshotColumn(null, column.columnName)
        SqlExpr.Binary(key, operator, SqlExpr.Parameter(SqlParameter.Named(parameter)))
    }
}

/** Cache the final labeled column in one lookup. No Field, callback, or row data escapes. */
internal fun projectedColumn(name: String, alias: String?): SqlSelectItem.Expr =
    CompiledSqlAstCache.getOrBuildNamed("projectColumn", 0L, alias, name) { label, column ->
        physicalColumnItem(column, label)
    }

/** Default columns use a property alias only when it differs from the physical name. */
internal fun physicalColumn(name: String, column: String): SqlSelectItem.Expr =
    physicalColumnItem(column, name.takeIf { it != column })

/** Both default and explicit projections share the same immutable source identifier. */
private fun physicalColumnItem(name: String, alias: String?): SqlSelectItem.Expr {
    val column = snapshotColumn(null, name)
    val source = SqlSelectItemSource(null, name, identifier = column.identifier)
    return columnItem(column, alias, alias ?: name, source)
}

/** Keep alias resolution metadata identical for cached columns and explicitly bound items. */
internal fun columnItem(
    expr: SqlExpr,
    alias: String?,
    outputName: String,
    source: SqlSelectItemSource
) = SqlSelectItem.Expr(
    expr = expr,
    alias = alias,
    metadata = SqlSelectItemAliasMetadata(
        outputName = outputName,
        expression = expr,
        scope = if (alias == null) SqlSelectItemSourceScope.Source else SqlSelectItemSourceScope.Selected,
        source = source,
        userReferenceable = true
    )
)

private const val PAGE_OFFSET_MASK = 0xffff_ffffL
