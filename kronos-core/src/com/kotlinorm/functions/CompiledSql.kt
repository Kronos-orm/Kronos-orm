/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SourceIdentityScope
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

/** Compiler entry points. The receiver is the actual source model, never its nullable field value. */
fun compiledColumn(owner: KPojo, name: String): Field {
    val field = owner.__columns.first { it.name == name }
    val table = SourceIdentityScope.resolveTableName(owner, field.tableName)
    return if (table == field.tableName) field else field.copy(tableName = table)
}

fun compiledCurrent(owner: KPojo, name: String): SqlExpr =
    SqlExpr.Column(tableName = owner.__tableName, columnName = compiledColumn(owner, name).columnName)

fun compiledIncoming(owner: KPojo, name: String): SqlExpr =
    SqlExpr.ExcludedColumn(SqlIdentifier.of(compiledColumn(owner, name).columnName))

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

/** Unlike optional conditions in where, filter compares against a null argument. */
fun compiledFilterEquality(scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?): SqlExpr? {
    val operation = when {
        rhs != null -> kind
        kind == "NOT_EQ" || kind == "NULL_SAFE_NE" -> "NOT_NULL"
        else -> "NULL"
    }
    return compiledPredicate(scope, operation, lhs, rhs)
}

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

fun compiledSort(scope: KTableForSort<*>, value: Any, direction: String): Any? {
    val order = if (direction == "desc") SqlOrdering.Desc else SqlOrdering.Asc
    when (value) {
        is KPojo -> value.__columns.filter { it.isColumn }.forEach { scope.addSortField(it to order) }
        is String -> scope.addSortExpression(value.toRawSqlExpr(), order)
        else -> scope.addSortField(((value as? KronosFunctionExpr)?.expr ?: value) to order)
    }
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
