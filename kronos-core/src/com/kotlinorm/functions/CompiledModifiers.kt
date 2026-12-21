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
import com.kotlinorm.syntax.expr.SqlExpr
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
        is Field -> SqlExpr.Column(columnName = value.columnName)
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
 * Attach collected modifiers to the original function expression. Replay FILTER in the
 * destination predicate scope so its parameter values and field metadata travel together.
 * Build a window even when OVER has no partition or ordering expressions.
 */
fun compiledModifiedFunction(modifiers: CompiledModifiers): KronosFunctionExpr {
    val filter = modifiers.filter
    return modifiers.scope.applySqlModifiers(
        modifiers.function,
        if (filter == null) null else {
            {
                parameterValues.putAll(filter.parameterValues)
                parameterFields.putAll(filter.parameterFields)
                addCondition(filter.sqlExpr)
                null
            }
        },
        modifiers.order,
        modifiers.within,
        if (modifiers.window) SqlWindow(modifiers.partitions, modifiers.windowOrder) else null
    )
}
