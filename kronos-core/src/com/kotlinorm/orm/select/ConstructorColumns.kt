/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KTableForSelect.ProjectionItem
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.namedFunctionExpression
import com.kotlinorm.functions.resolveColumn
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.types.ToSelect
import kotlin.reflect.KType

/** Freeze the compiler's argument order once. Neither the source entity nor the DTO mapper is shared. */
@PublishedApi
internal fun constructorColumns(vararg items: Pair<String, SqlSelectItem.Expr>): List<Pair<String, SqlSelectItem.Expr>> =
    buildList(items.size) { addAll(items) }

/** A built-in aggregate such as max(it.amount) needs only one frozen column and its output label. */
@PublishedApi
internal fun constructorAggregate(name: String, column: String, alias: String): SqlSelectItem.Expr {
    val expression = namedFunctionExpression(name, listOf(snapshotColumn(null, column)))
    return SqlSelectItem.Expr(
        expression, alias, SqlSelectItemAliasMetadata(alias, expression, SqlSelectItemSourceScope.Aggregate)
    )
}

/**
 * For select { Summary(it.region, count() as Long) }, bind the compiler's ordered syntax directly.
 * The marker types, mapper and clause are the same as for a general constructor projection.
 */
@PublishedApi
internal fun <T : KPojo, R : Any> T.selectConstructorColumns(
    items: List<Pair<String, SqlSelectItem.Expr>>,
    mapper: (KronosRow) -> R,
    markerType: KType,
    nullableMarkerType: KType,
    resultType: KType
): ConstructorSelectClause<T, R> =
    selectConstructorColumns(items, mapper, markerType, nullableMarkerType, resultType, null)

/** The compiler supplies either null or the immediate terminal token, never a second projection. */
@PublishedApi
internal fun <T : KPojo, R : Any> T.selectConstructorColumns(
    items: List<Pair<String, SqlSelectItem.Expr>>,
    mapper: (KronosRow) -> R,
    markerType: KType,
    nullableMarkerType: KType,
    resultType: KType,
    selection: ToSelect<T, Any?>
): ConstructorSelectClause<T, R> {
    val query = SelectClause<T, KPojo, T>(this, selection, markerType, nullableMarkerType)
    query.context.withSourceScope { query.captureConstructorColumns(items) }
    return ConstructorSelectClause(query, resultType, compilerConstructorMapper(mapper))
}

/**
 * Read each field exactly once and in constructor order. If a relation or a routed source needs
 * the general partitioner, convert only the captured prefix. Never replay descriptor getters.
 * A later getter may also change the alias or a previously recorded field, so verify all columns
 * again before adopting the physical selection.
 */
private fun SelectClause<*, *, *>.captureConstructorColumns(items: List<Pair<String, SqlSelectItem.Expr>>) {
    val binding = context.sourceBinding
    var physical = if (binding.requiresRebinding || binding.derived) null else PhysicalSelection()
    var records: MutableList<ProjectionItem>? = null
    for (index in items.indices) {
        val (property, candidate) = items[index]
        val record = captureConstructorItem(binding, physical, property, candidate) ?: continue
        if (records == null) {
            records = physical?.records() ?: ArrayList(items.size)
            physical = null
        }
        records.add(record)
    }
    finishConstructorColumns(records, physical)
}

/** Return a record only when the physical prefix cannot absorb this item. */
private fun SelectClause<*, *, *>.captureConstructorItem(
    binding: SourceBinding,
    target: PhysicalSelection?,
    property: String,
    candidate: SqlSelectItem.Expr
): ProjectionItem? {
    if (candidate.expr is SqlExpr.Column) {
        val source = compiledColumn(pojo, property)
        val label = checkNotNull(candidate.metadata).outputName
        val field = source.copy(name = label)
        if (target?.appendColumn(field, candidate) == true) return null
        return ProjectionItem.FieldItem(field, binding.projectionColumn(source), label)
    }
    // A nullary aggregate has no source property and must not trigger __columns.
    val item = if (property.isEmpty()) candidate else binding.bindAggregate(pojo, property, candidate)
    if (target?.append(item) == true) return null
    return ProjectionItem.SelectItemValue(item)
}

private fun SelectClause<*, *, *>.finishConstructorColumns(
    records: MutableList<ProjectionItem>?,
    physical: PhysicalSelection?
) {
    if (records == null && physical != null && adoptProjection(physical)) return
    context.setProjectionItems(records ?: checkNotNull(physical).records(), null)
}

/**
 * Keep qualification identical to a unary SQL function in the ordinary DSL, including an
 * enclosing JOIN. Only the current invocation receives the replacement column and metadata.
 */
private fun SourceBinding.bindAggregate(owner: KPojo, property: String, item: SqlSelectItem.Expr): SqlSelectItem.Expr {
    val bound = bindField(compiledColumn(owner, property))
    val qualifier = alias ?: if (KronosFunctionExpressions.fieldArgumentsAreQualified()) {
        bound.tableName.takeIf { it.isNotBlank() }
    } else null
    val function = item.expr as SqlExpr.Function
    val original = function.args.single()
    val column = original.resolveColumn(qualifier, columnName(bound))
    if (column === original) return item
    // Keep the output metadata and SQL expression on precisely the same argument tree.
    val expression = function.copy(args = listOf(column))
    return item.copy(expr = expression, metadata = checkNotNull(item.metadata).copy(expression = expression))
}
