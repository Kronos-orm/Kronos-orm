/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem

/** One aggregate or window invocation. Keep partition and ordering lists separate. */
class CompiledModifiers internal constructor(
    internal val scope: KTableForSelect<*>,
    internal val function: KronosFunctionExpr,
    internal val window: Boolean
) {
    internal val partitions = mutableListOf<SqlExpr>()
    internal val windowOrder = mutableListOf<SqlOrderingItem>()
    internal val order = mutableListOf<SqlOrderingItem>()
    internal val within = mutableListOf<SqlOrderingItem>()
    internal var filter: KTableForCondition<*>? = null
}

fun compiledModifiers(scope: KTableForSelect<*>, function: KronosFunctionExpr, window: String): CompiledModifiers =
    CompiledModifiers(scope, function, window == "over")

/**
 * Record a resolved SQL operand in the clause that owns it. Partition expressions carry
 * no direction, while aggregate, ordered-set, and window ordering remain independent.
 */
fun compiledModifierItem(
    modifiers: CompiledModifiers, clause: String, direction: String, value: Any
): CompiledModifiers {
    val expr = when (value) {
        is Field -> modifiers.scope.column(
            value, value.tableName.takeIf { KronosFunctionExpressions.fieldArgumentsAreQualified() }
        )
        is KronosFunctionExpr -> value.expr
        is SqlExpr -> value
        else -> error("Unsupported SQL modifier item")
    }
    val ordering = if (direction == "desc") SqlOrdering.Desc else SqlOrdering.Asc
    when (clause) {
        "partitionBy" -> modifiers.partitions += expr
        "windowOrder" -> modifiers.windowOrder += SqlOrderingItem(expr, ordering)
        "orderBy" -> modifiers.order += SqlOrderingItem(expr, ordering)
        "withinGroup" -> modifiers.within += SqlOrderingItem(expr, ordering)
        else -> error("Unknown SQL modifier $clause")
    }
    return modifiers
}

fun compiledAggregateCondition(scope: KTableForSelect<*>): KTableForCondition<KPojo> =
    KTableForCondition(scope.sourceBinding)

fun compiledModifierPredicate(
    modifiers: CompiledModifiers, condition: KTableForCondition<*>
): CompiledModifiers {
    modifiers.filter = condition
    return modifiers
}

/**
 * Merge predicate bindings on every evaluation, including hits. The resulting parameter
 * names and slots belong to the shape. Captured arguments or an opaque FILTER keep the
 * ordinary path so the shared cache never retains request data.
 */
fun compiledModifiedFunction(modifiers: CompiledModifiers, callSiteId: String = ""): KronosFunctionExpr {
    val predicate = modifiers.filter?.let { modifiers.scope.resolveAggregateFilter(it) }
    val expression = if (callSiteId.isEmpty() || predicate?.isReusableFilter() == false) {
        modifiers.buildExpression(predicate)
    } else {
        // The base and ordering operands have already been classified by FIR.
        val (shape, arguments) = modifiers.cacheShape(predicate)
        CompiledSqlAstCache.functionExpression(callSiteId, shape, arguments) {
            modifiers.buildExpression(predicate)
        }
    }
    return modifiers.function.copy(expr = expression)
}

/** Copy the mutable collector only on misses. Empty OVER still requires a window node. */
private fun CompiledModifiers.buildExpression(predicate: SqlExpr?): SqlExpr =
    scope.modifiedExpression(
        function, predicate, order.toList(), within.toList(),
        if (window) SqlWindow(partitions.toList(), windowOrder.toList()) else null
    )

/**
 * FILTER can contain arbitrary Kotlin callbacks. Admit only SQL comparisons whose leaves
 * are columns, null checks or parameter references. Inlined runtime literals, raw SQL and
 * independent subqueries cannot be classified safely here.
 */
private fun SqlExpr.isReusableFilter(): Boolean = when (this) {
    is SqlExpr.Column, is SqlExpr.Parameter, SqlExpr.NullLiteral -> true
    is SqlExpr.Unary -> expr.isReusableFilter()
    is SqlExpr.Binary -> left.isReusableFilter() && right.isReusableFilter()
    is SqlExpr.Between -> expr.isReusableFilter() && start.isReusableFilter() && end.isReusableFilter()
    is SqlExpr.In -> expr.isReusableFilter() &&
        (`in` as? SqlInRightOperand.Values)?.items?.all { it.isReusableFilter() } == true
    else -> false
}

/**
 * Encode clause boundaries and directions separately from operands. Moving a key from
 * ORDER BY into WITHIN GROUP changes the function even if every column is unchanged.
 */
private fun CompiledModifiers.cacheShape(predicate: SqlExpr?): Pair<String, List<SqlExpr>> {
    val arguments = ArrayList<SqlExpr>(2 + partitions.size + order.size + within.size + windowOrder.size)
    arguments += function.expr
    if (predicate != null) arguments += predicate
    arguments.addAll(partitions)
    val shape = buildString {
        append("compiled-modifiers-v2:")
        append(if (window) '1' else '0')
        append(if (predicate == null) '0' else '1')
        append(':').append(partitions.size)
        appendOrdering(order, arguments)
        appendOrdering(within, arguments)
        appendOrdering(windowOrder, arguments)
    }
    return shape to arguments
}

/** Record the direction and null precedence without allocating SQL literals for cache keys. */
private fun StringBuilder.appendOrdering(items: List<SqlOrderingItem>, arguments: MutableList<SqlExpr>) {
    append(':')
    for (item in items) {
        append(item.ordering?.name ?: "-").append('/').append(item.nullsOrdering?.name ?: "-").append(',')
        arguments += item.expr
    }
}
