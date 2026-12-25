/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.functions.KronosFunctionExpressions.asFunctionArgExpr
import com.kotlinorm.beans.dsl.SqlSlotBinding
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
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlCaseBranch
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.reflect.KType
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.utils.firstColumnNamed

/** Compiler entry points. The receiver is the actual source model, never its nullable field value. */
fun compiledColumn(owner: KPojo, name: String): Field =
    owner.__columns.firstColumnNamed(name).forSource(owner)

/**
 * Register one runtime value for an AST parameter slot emitted by FIR.
 *
 * Return the selected placeholder because an earlier subtree may already own the requested
 * slot. The caller must embed this parameter to preserve the binding after composition.
 */
fun compiledBindSlot(
    scope: KTableForCondition<*>,
    callSiteId: String,
    slotId: Int,
    value: Any?,
    field: Field?,
    sourceType: KType?,
    sourceTypeInfo: StaticTypeInfo?,
    elementSourceType: KType? = null,
    elementSourceTypeInfo: StaticTypeInfo? = null
): SqlExpr.Parameter = scope.bindCompiledSlot(
    callSiteId, slotId, value, field, sourceType, sourceTypeInfo, elementSourceType, elementSourceTypeInfo
)

/** Emit a scalar comparison through the shape cache without constructing candidate SQL nodes. */
fun compiledScalarComparison(
    scope: KTableForCondition<*>,
    callSiteId: String,
    shapeCode: Long,
    operator: SqlBinaryOperator,
    owner: KPojo,
    fieldName: String,
    value: Any?,
    sourceType: KType?,
    sourceTypeInfo: StaticTypeInfo?,
    functionName: String? = null
): SqlExpr {
    require(operator !is SqlBinaryOperator.UnsafeCustom)
    return scope.compiledScalarComparison(
        callSiteId, shapeCode, operator, owner, fieldName, value, sourceType, sourceTypeInfo, functionName
    )
}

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
    val expression = buildFunction(name, values.map { it.asFunctionArgExpr() })
    val label = if (name == "kotlin.substringFrom" || name == "kotlin.substringRange") "substr" else name
    return KronosFunctionExpr(expression, label)
}

/** Predicate and assignment boundaries still use the logical SQL name for field metadata. */
fun compiledNamedExpression(expression: SqlExpr, name: String): KronosFunctionExpr =
    KronosFunctionExpr(expression, name)

/** Standalone DSL collectors have no query bindings. Their expression trees remain local. */
fun compiledProjectionSite(scope: KTableForSelect<*>, callSiteId: String): String =
    if (scope.projectionSlots == null) "" else callSiteId

/**
 * Evaluate each captured operand once and store its declared type beside its execution value.
 * A null remains a literal for equality and CASE semantics. Non-null values use an immutable
 * placeholder, with a distinct id if a reusable selector appears twice in one statement.
 */
fun compiledProjectionSlot(scope: KTableForSelect<*>, callSiteId: String, value: Any?, sourceType: KType): Any? {
    val slots = scope.projectionSlots ?: return value
    if (value == null) return null
    val slot = slots.availableSlot(SqlParameter.SlotRef(callSiteId, 0))
    slots.bind(slot, SqlSlotBinding(value, field = null, sourceType = sourceType))
    return CompiledSqlAstCache.parameterSlot(slot.callSiteId, slot.slotId)
}

/**
 * Build a compiler-resolved SQL-only function subtree from cached child columns and
 * already cached child functions. Captured Kotlin operands contribute only parameter slots.
 * Standalone collectors send an empty site so their literal values never enter the cache.
 */
fun compiledCachedFunction(callSiteId: String, name: String, vararg values: Any?): SqlExpr {
    if (callSiteId.isEmpty()) return buildFunction(name, values.map { it.asFunctionArgExpr() })
    // The Kotlin vararg already owns the arguments. Do not allocate a second array or
    // convert the common unary, binary and ternary cases to lists on a cache hit.
    var first: SqlExpr? = null
    var second: SqlExpr? = null
    var third: SqlExpr? = null
    val extraArguments = values.size - INLINE_FUNCTION_ARGUMENTS
    val tail = if (extraArguments > 0) ArrayList<SqlExpr>(extraArguments) else null
    for (index in values.indices) {
        val operand = cachedOperand(callSiteId, index, values[index])
            ?: return buildFunction(name, values.map { it.asFunctionArgExpr() })
        when (index) {
            0 -> first = operand
            1 -> second = operand
            2 -> third = operand
            else -> checkNotNull(tail).add(operand)
        }
    }
    return CompiledSqlAstCache.scalar(callSiteId, "function", name, first, second, third, tail, ::buildFunction)
}

/** Cache a scalar operator only when the compiler proved all operands value-free. */
fun compiledCachedBinary(callSiteId: String, kind: String, left: Any?, right: Any?): SqlExpr {
    if (callSiteId.isNotEmpty()) {
        val lhs = cachedOperand(callSiteId, 0, left)
        val rhs = cachedOperand(callSiteId, 1, right)
        if (lhs != null && rhs != null) {
            return CompiledSqlAstCache.scalar(callSiteId, "binary", kind, lhs, rhs, null, null, ::buildConditional)
        }
    }
    return buildConditional(kind, listOf(left.asFunctionArgExpr(), right.asFunctionArgExpr()))
}

/** Cache the bounds and negation together with the tested operand. */
fun compiledCachedBetween(callSiteId: String, kind: String, value: Any?, start: Any?, end: Any?): SqlExpr =
    ternaryExpression(callSiteId, kind, value, start, end)

/** Preserve the order of CASE branches, including any existing fallback expression. */
fun compiledCachedCase(callSiteId: String, test: Any?, result: Any?, fallback: Any?): SqlExpr =
    ternaryExpression(callSiteId, "CASE", test, result, fallback)

/**
 * Both CASE and BETWEEN require three operands. An empty site or an opaque operand
 * keeps the expression local. On hits pass the nodes directly without a list or array.
 */
private fun ternaryExpression(site: String, kind: String, a: Any?, b: Any?, c: Any?): SqlExpr {
    if (site.isNotEmpty()) {
        val first = cachedOperand(site, 0, a)
        val second = cachedOperand(site, 1, b)
        val third = cachedOperand(site, 2, c)
        if (first != null && second != null && third != null) {
            return CompiledSqlAstCache.scalar(site, "ternary", kind, first, second, third, null, ::buildConditional)
        }
    }
    return buildConditional(kind, listOf(a.asFunctionArgExpr(), b.asFunctionArgExpr(), c.asFunctionArgExpr()))
}

/** A non-capturing builder keeps cache lookups free of bound receiver references. */
private fun buildConditional(kind: String, arguments: List<SqlExpr>): SqlExpr =
    if (kind == "CASE") buildCase(arguments) else KronosFunctionExpressions.conditionalExpression(kind, arguments)

/** Keep the original order when flattening consecutive ELSE CASE clauses on a miss. */
private fun buildCase(arguments: List<SqlExpr>): SqlExpr {
    val branch = SqlCaseBranch(arguments[0], arguments[1])
    val tail = arguments[2] as? SqlExpr.Case
    return if (tail == null) SqlExpr.Case(listOf(branch), arguments[2]) else {
        val branches = buildList {
            add(branch)
            addAll(tail.branches)
        }
        SqlExpr.Case(branches, tail.default)
    }
}

/**
 * Resolve a single compiler-approved operand. The cache key must use the current table
 * qualification and the exact slot reference. Caller-supplied SQL and opaque Kotlin
 * values keep the ordinary path, where they cannot enter a shared expression.
 */
private fun cachedOperand(site: String, index: Int, value: Any?): SqlExpr? = when (value) {
    is Field -> if (!value.isColumn) null else {
        val table = value.tableName.takeIf {
            KronosFunctionExpressions.fieldArgumentsAreQualified() && it.isNotBlank()
        }
        CompiledSqlAstCache.column(site, FUNCTION_COLUMN_SHAPE_BASE + index, table, value.columnName)
    }
    is KronosFunctionExpr -> value.expr
    is SqlExpr -> when (value) {
        is SqlExpr.Parameter -> value.takeIf { it.parameter is SqlParameter.SlotRef }
        is SqlExpr.Function, is SqlExpr.Binary, is SqlExpr.Between, is SqlExpr.Case, is SqlExpr.Coalesce,
        is SqlExpr.Column, is SqlExpr.ExcludedColumn, SqlExpr.NullLiteral,
        is SqlExpr.StringLiteral, is SqlExpr.NumberLiteral, is SqlExpr.BooleanLiteral -> value
        else -> null
    }
    null -> SqlExpr.NullLiteral
    is Boolean -> SqlExpr.BooleanLiteral(value)
    is Number -> SqlExpr.NumberLiteral(value.toString())
    is String -> SqlExpr.StringLiteral(value)
    is Char -> SqlExpr.StringLiteral(value.toString())
    else -> null
}

/**
 * Keep Kotlin's zero-based substring start and exclusive end equivalent to SQL's
 * one-based start and length. Both ordinary and cached calls use this same builder.
 */
private fun buildFunction(name: String, arguments: List<SqlExpr>): SqlExpr {
    if (name != "kotlin.substringFrom" && name != "kotlin.substringRange") {
        return KronosFunctionExpressions.callExpression(name, arguments)
    }
    val start = SqlExpr.Binary(arguments[1], SqlBinaryOperator.Plus, SqlExpr.NumberLiteral("1"))
    val length = if (name == "kotlin.substringFrom") {
        SqlExpr.Binary(SqlExpr.NumberLiteral(Int.MAX_VALUE.toString()), SqlBinaryOperator.Minus, start)
    } else {
        SqlExpr.Binary(arguments[2], SqlBinaryOperator.Minus, arguments[1])
    }
    return KronosFunctionExpressions.callExpression("substr", listOf(arguments[0], start, length))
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

/** Keep the projection label outside nested syntax and the shared AST cache. */
fun compiledProjectExpression(scope: KTableForSelect<*>, expression: SqlExpr, alias: String): Any? {
    scope.addExpression(expression, alias)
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

/** Add a selected field through the FIR shape cache while preserving its current Field metadata. */
fun compiledProjectColumn(
    scope: KTableForSelect<*>,
    owner: KPojo,
    name: String,
    alias: String,
    callSiteId: String,
    shapeCode: Long
): Any? {
    scope.addCompiledColumn(owner, name, alias, callSiteId, shapeCode)
    return null
}

/** Add a unary registered SQL function over one source field through the syntax AST cache. */
fun compiledProjectFunction(
    scope: KTableForSelect<*>,
    owner: KPojo,
    fieldName: String,
    functionName: String,
    alias: String,
    callSiteId: String,
    shapeCode: Long
): Any? {
    scope.addCompiledFunction(owner, fieldName, functionName, alias, callSiteId, shapeCode)
    return null
}

fun compiledSourceValue(scope: KTableForCondition<*>, name: String): Any? =
    scope.sourceValueByFieldName(name)

/** Source WHERE treats a captured null as data. Resolve that shape before looking up the AST. */
fun compiledFilterEquality(
    scope: KTableForCondition<*>, kind: String, lhs: Any?, rhs: Any?, site: String? = null
): SqlExpr? {
    val operation = when {
        rhs != null -> kind
        kind == "NOT_EQ" || kind == "NULL_SAFE_NE" -> "NOT_NULL"
        else -> "NULL"
    }
    return if (site == null) compiledPredicate(scope, operation, lhs, rhs)
    else compiledCachedPredicate(scope, site, operation, lhs, rhs, false)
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
            if (field.isColumn) scope.addOrdered(field.forSource(value), order)
        }
        is String -> scope.addSortExpression(value.toRawSqlExpr(), order)
        else -> scope.addOrdered((value as? KronosFunctionExpr)?.expr ?: value, order)
    }
    return null
}

/** Add a simple field ordering without constructing an intermediate column-expression node. */
fun compiledSortColumn(
    scope: KTableForSort<*>,
    owner: KPojo,
    name: String,
    direction: String,
    callSiteId: String,
    shapeCode: Long
): Any? {
    val ordering = when (direction) {
        "desc" -> SqlOrdering.Desc
        "asc" -> SqlOrdering.Asc
        else -> scope.defaultOrdering
    }
    scope.addCompiledColumn(owner, name, ordering, callSiteId, shapeCode)
    return null
}

/** Add a cached unary SQL function to ORDER BY without constructing a wrapper per invocation. */
fun compiledSortFunction(
    scope: KTableForSort<*>,
    owner: KPojo,
    fieldName: String,
    functionName: String,
    direction: String,
    callSiteId: String,
    shapeCode: Long
): Any? {
    scope.addCompiledFunctionSort(owner, fieldName, functionName, direction, callSiteId, shapeCode)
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

private const val INLINE_FUNCTION_ARGUMENTS = 3
private const val FUNCTION_COLUMN_SHAPE_BASE = 0x0002_0001_0000_0000L
