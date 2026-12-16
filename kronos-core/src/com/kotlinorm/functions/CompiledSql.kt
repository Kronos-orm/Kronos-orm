/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.dsl.KTableForReference
import com.kotlinorm.beans.dsl.KTableForInsertSelect
import com.kotlinorm.beans.dsl.toRawSqlExpr
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr

/** Compiler entry points. The receiver is the actual source model, never its nullable field value. */
fun compiledColumn(owner: KPojo, name: String): Field = owner.__columns.first { it.name == name }

fun compiledFunction(name: String, vararg values: Any?): KronosFunctionExpr {
    if (name != "kotlin.substringFrom" && name != "kotlin.substringRange") {
        return KronosFunctionExpressions.callArgs(name, values.asList())
    }
    val start = KronosFunctionExpressions.callArgs("add", listOf(values[1], 1))
    val length = if (name == "kotlin.substringFrom") {
        KronosFunctionExpressions.callArgs("sub", listOf(Int.MAX_VALUE, start))
    } else {
        KronosFunctionExpressions.callArgs("sub", listOf(values[2], values[1]))
    }
    return KronosFunctionExpressions.callArgs("substr", listOf(values[0], start, length))
}

fun compiledBinary(kind: String, left: Any?, right: Any?): KronosFunctionExpr =
    KronosFunctionExpressions.conditional(kind, listOf(left, right))

fun compiledCase(test: Any?, result: Any?, fallback: Any?): KronosFunctionExpr {
    val tail = (fallback as? KronosFunctionExpr)?.expr as? SqlExpr.Case
    val head = KronosFunctionExpressions.conditional("CASE", listOf(test, result, fallback))
    if (tail == null) return head
    val branch = (head.expr as SqlExpr.Case).branches.single()
    return head.copy(expr = SqlExpr.Case(listOf(branch) + tail.branches, tail.default))
}

fun compiledAll(scope: KTableForSelect<*>, owner: KPojo): Any? {
    owner.__columns.filter { it.isColumn }.forEach { field ->
        if (scope is KTableForSort<*>) scope.addSortField(field) else scope.addField(field)
    }
    return null
}

fun compiledProject(scope: KTableForSelect<*>, value: Any?, alias: String): Any? {
    when (value) {
        is Field -> scope.addField(if (alias.isEmpty()) value else value.copy(name = alias))
        is KronosFunctionExpr -> scope.addFunction(if (alias.isEmpty()) value else value.alias(alias))
        is String -> scope.addRawSql(value, alias.ifEmpty { null })
        else -> error("Unsupported projection value")
    }
    return null
}

fun compiledSourceValue(scope: KTableForCondition<*>, name: String): Any? =
    scope.sourceValueByFieldName(name)

fun compiledPredicate(scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?): SqlExpr? {
    val function = lhs as? KronosFunctionExpr
    val field = lhs as? Field ?: function?.let { Field(it.functionName, it.functionName) }
    val left = function?.expr
    return when (kind) {
        "LIKE", "NOT_LIKE" -> scope.likeConditionExpr(field, left, kind == "NOT_LIKE", rhs)
        "REGEXP", "NOT_REGEXP" -> scope.regexpConditionExpr(field, left, kind == "NOT_REGEXP", rhs)
        "CONTAINS" -> scope.containsConditionExpr(field, left, false, rhs)
        "STARTS" -> scope.startsWithConditionExpr(field, left, false, rhs)
        "ENDS" -> scope.endsWithConditionExpr(field, left, false, rhs)
        "BETWEEN", "NOT_BETWEEN" -> scope.betweenConditionExpr(field, left, kind == "NOT_BETWEEN", rhs)
        "IN" -> scope.inConditionExpr(field, left, false, rhs)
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
    if (value is String) scope.addSortExpression(value.toRawSqlExpr(), order)
    else scope.addSortField(((value as? KronosFunctionExpr)?.expr ?: value) to order)
    return null
}

fun compiledInsert(scope: KTableForInsertSelect<*>, value: Any?): Any? {
    scope.addValue(value)
    return null
}

fun compiledReference(scope: KTableForReference<*>, owner: KPojo, name: String): Any? {
    scope.addField(compiledColumn(owner, name))
    return null
}

fun <T> compiledAssignment(scope: KTableForSet<*>, field: Field, value: T): T {
    scope.setValue(field, value)
    return value
}
