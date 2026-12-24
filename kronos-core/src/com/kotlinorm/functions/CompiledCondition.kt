/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.cache.kPojoFieldMapCache
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr

/**
 * Build the negated form through the same scope as the positive operator. This preserves the
 * operator's parameter base and the query-specific policy for null or empty values.
 */
fun compiledNegativePredicate(scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?): SqlExpr? {
    // Retain function parameter metadata alongside its SQL expression.
    val function = lhs as? KronosFunctionExpr
    val field = lhs as? Field ?: function?.let { Field(it.functionName, it.functionName) }
    val left = function?.expr
    return when (kind) {
        "IN" -> scope.inConditionExpr(field, left, true, rhs)
        "CONTAINS" -> scope.containsConditionExpr(field, left, true, rhs)
        "STARTS" -> scope.startsWithConditionExpr(field, left, true, rhs)
        "ENDS" -> scope.endsWithConditionExpr(field, left, true, rhs)
        "GT" -> scope.greaterThanConditionExpr(field, left, true, rhs)
        "GT_EQ" -> scope.greaterThanOrEqualConditionExpr(field, left, true, rhs)
        "LT" -> scope.lessThanConditionExpr(field, left, true, rhs)
        "LT_EQ" -> scope.lessThanOrEqualConditionExpr(field, left, true, rhs)
        else -> error("Unknown negated predicate $kind")
    }
}

/** A resolved site can share its value-free EXISTS node across executions. */
fun compiledExists(
    scope: KTableForCondition<*>, query: KSelectable<*>, kind: String, site: String? = null
): SqlExpr? = if (site == null) scope.existsExpr(query, kind == "NOT_EXISTS")
else scope.cachedExists(site, query, kind == "NOT_EXISTS")

fun compiledRawCondition(scope: KTableForCondition<*>, value: Any?): SqlExpr? =
    scope.rawConditionExpr(null, null, false, (value as? KronosFunctionExpr)?.expr ?: value)

/**
 * Expand a row shorthand using the query's source-value snapshot. Exclude only named SQL
 * columns so projection aliases, relation metadata and ignored properties cannot add terms.
 */
fun compiledRowCondition(
    scope: KTableForCondition<*>,
    row: KPojo,
    kind: String,
    vararg excluded: String
): SqlExpr? {
    return scope.andExpr(row.__columns.filter { it.isColumn && it.name !in excluded }.map {
        scope.equalConditionExpr(compiledColumn(row, it.name), null, kind == "NOT_EQ", scope.sourceValueByFieldName(it.name))
    })
}

fun compiledTupleMembership(
    scope: KTableForCondition<*>,
    query: KSelectable<*>,
    kind: String,
    site: String,
    vararg fields: Field
): SqlExpr? = if (site.isEmpty()) {
    scope.inConditionExpr(null, scope.tupleExpr(fields.asList()), kind == "NOT_IN", query)
} else {
    scope.cachedTupleMembership(site, fields, query, kind == "NOT_IN")
}

/** Follow relation field metadata without invoking a getter on the placeholder entity. */
fun compiledRelatedColumn(owner: KPojo, vararg path: String): Field {
    var field = compiledColumn(owner, path.first())
    for (index in 1 until path.size) {
        val type = requireNotNull(field.kType) { "Missing relation type for ${field.name}" }
        field = requireNotNull(kPojoFieldMapCache[type]).getValue(path[index])
    }
    return field
}

/**
 * Bind each column of the query row to the corresponding value of a captured entity. Read
 * properties by name because the map used by toDataMap can omit otherwise comparable columns.
 */
fun compiledEntityEquality(scope: KTableForCondition<*>, owner: KPojo, other: KPojo, kind: String): SqlExpr? {
    return scope.andExpr(owner.__columns.filter { it.isColumn }.map {
        scope.equalConditionExpr(compiledColumn(owner, it.name), null, kind == "NOT_EQ", other[it.name])
    })
}

/**
 * Prepare the element matcher once and bind each value when the collection is traversed.
 * Negated text operations use the same per-operator parameter and no-value handling as scalar predicates.
 */
fun compiledElementMatch(scope: KTableForCondition<*>, field: Field, kind: String): (Any?) -> SqlExpr? =
    { value ->
        when (kind) {
            "NOT_CONTAINS", "NOT_STARTS", "NOT_ENDS" ->
                compiledNegativePredicate(scope, kind.removePrefix("NOT_"), field, value)
            else -> compiledPredicate(scope, kind, field, value)
        }
    }

/**
 * Resolve the connector once when building the element matcher. Both callbacks can
 * register bindings, so evaluate each exactly once even when one operand disappears.
 */
fun compiledElementGroup(
    scope: KTableForCondition<*>,
    kind: String,
    left: (Any?) -> SqlExpr?,
    right: (Any?) -> SqlExpr?
): (Any?) -> SqlExpr? {
    val operator = when (kind) {
        "AND" -> SqlBinaryOperator.And
        "OR" -> SqlBinaryOperator.Or
        else -> error("Unknown iterable connective $kind")
    }
    return { value -> scope.combineOperands(left(value), operator, right(value)) }
}

fun compiledIterableCondition(
    scope: KTableForCondition<*>,
    values: Iterable<*>,
    kind: String,
    predicate: (Any?) -> SqlExpr?
): SqlExpr? = compiledMappedCondition(scope, values, kind, predicate)

/** Preserve the source field's parameter name without changing the SQL function node. */
fun compiledNativeOperand(function: KronosFunctionExpr, parameterName: String): KronosFunctionExpr =
    function.copy(functionName = parameterName)

/**
 * Dispatch a typed element callback to the scope responsible for combining conditions. The
 * scope applies its empty-predicate policy after mapping, including when values are unavailable.
 */
fun <T> compiledMappedCondition(
    scope: KTableForCondition<*>,
    values: Iterable<T>,
    kind: String,
    predicate: (T) -> SqlExpr?
): SqlExpr? = when (kind) {
    "OR" -> scope.iterableAnyConditionExpr(values, predicate, false)
    "AND" -> scope.iterableAllConditionExpr(values, predicate, false)
    else -> error("Unknown iterable connective $kind")
}
