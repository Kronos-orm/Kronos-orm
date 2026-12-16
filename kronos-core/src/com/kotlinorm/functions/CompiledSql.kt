/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr

/** Compiler entry points. The receiver is the actual source model, never its nullable field value. */
fun compiledColumn(owner: KPojo, name: String): Field = owner.__columns.first { it.name == name }

fun compiledUnary(name: String, value: Any?): KronosFunctionExpr =
    KronosFunctionExpressions.callArgs(name, listOf(value))

fun compiledBinary(kind: String, left: Any?, right: Any?): KronosFunctionExpr =
    KronosFunctionExpressions.conditional(kind, listOf(left, right))

fun compiledCase(test: Any?, result: Any?, fallback: Any?): KronosFunctionExpr {
    val tail = (fallback as? KronosFunctionExpr)?.expr as? SqlExpr.Case
    val head = KronosFunctionExpressions.conditional("CASE", listOf(test, result, fallback))
    if (tail == null) return head
    val branch = (head.expr as SqlExpr.Case).branches.single()
    return head.copy(expr = SqlExpr.Case(listOf(branch) + tail.branches, tail.default))
}

fun compiledProject(scope: KTableForSelect<*>, value: Any?, alias: String): Any? {
    if (value is Field && alias.isEmpty()) scope.addField(value)
    else scope.addFunction(KronosFunctionExpressions.conditional("VALUE", listOf(value)).alias(alias))
    return null
}

fun compiledPredicate(scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?): SqlExpr? {
    val field = lhs as? Field
    val left = (lhs as? KronosFunctionExpr)?.expr
    return when (kind) {
        "AND" -> scope.andExpr(listOf(lhs as SqlExpr?, rhs as SqlExpr?))
        "OR" -> scope.orExpr(listOf(lhs as SqlExpr?, rhs as SqlExpr?))
        "NULL", "NOT_NULL" -> scope.isNullConditionExpr(field, left, kind == "NOT_NULL", null)
        "EQ", "NOT_EQ" -> scope.equalConditionExpr(field, left, kind == "NOT_EQ", rhs)
        "LT" -> scope.lessThanConditionExpr(field, left, false, rhs)
        "LT_EQ" -> scope.lessThanOrEqualConditionExpr(field, left, false, rhs)
        "GT" -> scope.greaterThanConditionExpr(field, left, false, rhs)
        "GT_EQ" -> scope.greaterThanOrEqualConditionExpr(field, left, false, rhs)
        else -> error("Unknown SQL predicate $kind")
    }
}

fun compiledFilter(scope: KTableForCondition<*>, predicate: SqlExpr?): Boolean? {
    scope.addCondition(predicate)
    return null
}

fun compiledSort(scope: KTableForSort<*>, value: Any, direction: String): Any? {
    val order = if (direction == "desc") SqlOrdering.Desc else SqlOrdering.Asc
    scope.addSortField(((value as? KronosFunctionExpr)?.expr ?: value) to order)
    return null
}
