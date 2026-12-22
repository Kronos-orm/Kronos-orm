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
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.utils.firstColumnNamed

/** Compiler entry points. The receiver is the actual source model, never its nullable field value. */
fun compiledColumn(owner: KPojo, name: String): Field =
    owner.__columns.firstColumnNamed(name).forSource(owner)

/** INSERT SELECT resolves generated properties against each source branch by SQL output name. */
fun compiledInsertOutput(owner: KPojo, name: String): Field =
    owner.__columns.firstColumnNamed(name).copy(columnName = name, tableName = "")

fun compiledCurrent(owner: KPojo, name: String): SqlExpr =
    SqlExpr.Column(tableName = owner.__tableName, columnName = compiledColumn(owner, name).columnName)

fun compiledIncoming(owner: KPojo, name: String): SqlExpr =
    SqlExpr.ExcludedColumn(SqlIdentifier.of(compiledColumn(owner, name).columnName))

/**
 * Build a resolved SQL function from compiled operands. Kotlin substring starts at zero
 * and its optional end index is exclusive. Convert that overload to a one-based SQL start
 * and a length before rendering the dialect-specific substring call.
 */
fun compiledFunction(name: String, vararg values: Any?): KronosFunctionExpr {
    if (name != "kotlin.substringFrom" && name != "kotlin.substringRange") {
        return KronosFunctionExpressions.callArgs(name, values.asList())
    }
    // Keep the offset arithmetic in SQL so the index can itself be a column or expression.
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

/** Preserve a closed range as a single SQL predicate in projections and CASE branches. */
fun compiledBetween(kind: String, value: Any?, start: Any?, end: Any?): KronosFunctionExpr =
    KronosFunctionExpressions.conditional(kind, listOf(value, start, end))

/** A safe call yields null only when its receiver is null. Inside let the receiver is non-null. */
fun compiledLetComparison(kind: String, receiver: Any, other: Any?): KronosFunctionExpr {
    if (other != null && other !is Field && other !is KronosFunctionExpr && other !is SqlExpr) {
        return compiledBinary(kind, receiver, other)
    }
    val missing = compiledBinary("EQ", receiver, null)
    val comparison = if (other == null) kind == "NOT_EQ"
        else compiledBinary(if (kind == "EQ") "NULL_SAFE_EQ" else "NULL_SAFE_NE", receiver, other)
    return compiledCase(missing, null, comparison)
}

fun compiledLetPredicate(scope: KTableForCondition<*>, kind: String, receiver: Any, other: Any?): SqlExpr? {
    if (other == null || other is Field || other is KronosFunctionExpr || other is SqlExpr) {
        return compiledLetComparison(kind, receiver, other).expr
    }
    return compiledPredicate(scope, kind, receiver, other)
}

fun compiledCase(test: Any?, result: Any?, fallback: Any?): KronosFunctionExpr {
    val tail = (fallback as? KronosFunctionExpr)?.expr as? SqlExpr.Case
    val head = KronosFunctionExpressions.conditional("CASE", listOf(test, result, fallback))
    if (tail == null) return head
    val branch = (head.expr as SqlExpr.Case).branches.single()
    return head.copy(expr = SqlExpr.Case(listOf(branch) + tail.branches, tail.default))
}

/** Expand an explicit row projection using that row's source identity. */
fun compiledAll(scope: KTableForSelect<*>, owner: KPojo): Any? {
    for (field in owner.__columns) {
        if (!field.isColumn) continue
        val projected = field.forSource(owner)
        if (scope is KTableForSort<*>) scope.addSortField(projected) else scope.addField(projected)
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

/** Unlike optional conditions in where, filter compares against a null argument. */
fun compiledFilterEquality(scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?): SqlExpr? {
    val operation = when {
        rhs != null -> kind
        kind == "NOT_EQ" || kind == "NULL_SAFE_NE" -> "NOT_NULL"
        else -> "NULL"
    }
    return compiledPredicate(scope, operation, lhs, rhs)
}

/**
 * Compose logical nodes from already-built SQL predicates. For a leaf, pass either the
 * field or scalar SQL expression into the condition scope so it can bind the right-hand
 * value with the same field metadata and parameter naming as an ordinary condition.
 */
fun compiledPredicate(scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?): SqlExpr? {
    return when (kind) {
        "AND" -> scope.andExpr(listOf(lhs as SqlExpr?, rhs as SqlExpr?))
        "OR" -> scope.orExpr(listOf(lhs as SqlExpr?, rhs as SqlExpr?))
        else -> {
            val function = lhs as? KronosFunctionExpr
            val field = lhs as? Field ?: function?.let { Field(it.functionName, it.functionName) }
            scope.valuePredicate(kind, field, function?.expr, rhs)
        }
    }
}

private fun KTableForCondition<*>.valuePredicate(kind: String, field: Field?, left: SqlExpr?, rhs: Any?): SqlExpr? =
    when (kind) {
        "BETWEEN", "NOT_BETWEEN" -> betweenConditionExpr(field, left, kind == "NOT_BETWEEN", rhs)
        "IN" -> inConditionExpr(field, left, false, rhs)
        "NULL", "NOT_NULL" -> isNullConditionExpr(field, left, kind == "NOT_NULL", null)
        "NULL_SAFE_EQ", "NULL_SAFE_NE" -> nullableEquality(field, left, kind == "NULL_SAFE_EQ", rhs)
        "EQ", "NOT_EQ" -> equalConditionExpr(field, left, kind == "NOT_EQ", rhs)
        "LT", "LT_EQ", "GT", "GT_EQ" -> orderingPredicate(kind, field, left, rhs)
        else -> textPredicate(kind, field, left, rhs)
    }

private fun KTableForCondition<*>.textPredicate(kind: String, field: Field?, left: SqlExpr?, rhs: Any?): SqlExpr? =
    when (kind) {
        "LIKE", "NOT_LIKE" -> likeConditionExpr(field, left, kind == "NOT_LIKE", rhs)
        "REGEXP", "NOT_REGEXP" -> regexpConditionExpr(field, left, kind == "NOT_REGEXP", rhs)
        "CONTAINS" -> containsConditionExpr(field, left, false, rhs)
        "STARTS" -> startsWithConditionExpr(field, left, false, rhs)
        "ENDS" -> endsWithConditionExpr(field, left, false, rhs)
        else -> error("Unknown SQL predicate $kind")
    }

private fun KTableForCondition<*>.orderingPredicate(kind: String, field: Field?, left: SqlExpr?, rhs: Any?): SqlExpr? =
    when (kind) {
        "LT" -> lessThanConditionExpr(field, left, false, rhs)
        "LT_EQ" -> lessThanOrEqualConditionExpr(field, left, false, rhs)
        "GT" -> greaterThanConditionExpr(field, left, false, rhs)
        "GT_EQ" -> greaterThanOrEqualConditionExpr(field, left, false, rhs)
        else -> error("Unknown SQL ordering predicate $kind")
    }

private fun KTableForCondition<*>.nullableEquality(field: Field?, left: SqlExpr?, equal: Boolean, rhs: Any?): SqlExpr? {
    val comparison = equalConditionExpr(field, left, !equal, rhs)
    if (rhs == null) return comparison
    check(comparison is SqlExpr.Binary) { "Expected binary equality for a nullable SQL operand" }
    return comparison.copy(operator = SqlBinaryOperator.IsDistinctFrom(withNot = equal))
}

fun compiledFilter(scope: KTableForCondition<*>, predicate: SqlExpr?): Boolean? {
    scope.addCondition(predicate)
    return null
}

/**
 * Record ascending or descending ordering. When ordering by a complete row, every
 * mapped column inherits the direction and belongs to that row's query source.
 */
fun compiledSort(scope: KTableForSort<*>, value: Any, direction: String): Any? {
    val order = when (direction) {
        "desc" -> SqlOrdering.Desc
        "asc" -> SqlOrdering.Asc
        else -> scope.defaultOrdering
    }
    when (value) {
        is KPojo -> for (field in value.__columns) {
            if (field.isColumn) scope.addSortField(field.forSource(value) to order)
        }
        is String -> scope.addSortExpression(value.toRawSqlExpr(), order)
        else -> scope.addSortField(((value as? KronosFunctionExpr)?.expr ?: value) to order)
    }
    return null
}

/** Record exactly one projection row. Kotlin evaluates the vararg expressions in source order. */
fun compiledInsertRow(scope: KTableForInsertSelect<*>, vararg cells: Any?): Any? {
    scope.addRow(cells.asList())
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

fun compiledSet(scope: KTableForSet<*>, field: Field, value: Any?) {
    scope.setValue(field, value)
}

fun <T> compiledAssignment(scope: KTableForSet<*>, field: Field, value: T): T {
    scope.setValue(field, value)
    return value
}
