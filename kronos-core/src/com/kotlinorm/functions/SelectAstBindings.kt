/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.comparisonParameterBaseName
import com.kotlinorm.beans.dsl.comparisonTableName
import com.kotlinorm.database.isFrozenLabel
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.ConstructorSelectClause
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.SelectOrderItem
import com.kotlinorm.orm.select.qualifySourceAliasIfPresent
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrderingItem
import kotlin.reflect.KType

/**
 * Bind a compiler-owned comparison, e.g. { it.id == key }. The property name resolves
 * live metadata while the AST owns the operator, identifiers and placeholder. Only
 * stable, non-null inputs reach this entry. Nullable or gated expressions keep their
 * normal callback, including the choice between IS NULL and a bound comparison.
 */
@PublishedApi
internal fun <S : KPojo, R : KPojo, C : KPojo> SelectClause<S, R, C>.bindWhere(
    predicate: SqlExpr.Binary, name: String, value: Any, source: KType?
): SelectClause<S, R, C> {
    context.withSourceScope {
        val binding = context.sourceBinding
        val operation = context.operationType
        val field = compiledColumn(pojo, name)
        require(predicate.operator !is SqlBinaryOperator.UnsafeCustom)
        if (source != null) {
            val slots = SqlSlotBindings()
            context.captureSlotCondition(slots.bindColumn(binding, predicate, field, value, source), slots)
        } else {
            bindNamedCondition(binding, operation, predicate, field, value)
        }
    }
    return this
}

/**
 * A caller that can patch a parameter needs the same public name as the DSL
 * recorder. Keep allocation for write-select and patchable predicates out of
 * the typed-slot entry. The caller still owns the original source frame.
 */
private fun <S : KPojo> SelectClause<S, *, *>.bindNamedCondition(
    binding: SourceBinding, operation: KOperationType, predicate: SqlExpr.Binary, field: Field, value: Any
) {
    if (operation == KOperationType.SELECT) {
        val key = field.comparisonParameterBaseName(predicate.operator)
        val condition = predicate.bindNamed(binding, field, key)
        context.captureNamedPredicate(condition.qualifySourceAliasIfPresent(context.sourceTableAlias), key, value, field)
        return
    }
    // An internal write-select keeps its regular parameter allocator.
    val table = KTableForCondition<S>(binding)
    table.operationType = operation
    val key = table.recordComparisonParameter(field, value, predicate.operator)
    table.addCondition(predicate.bindNamed(binding, field, key))
    context.capturePredicate(table, false)
}

/**
 * Bind a conjunction or disjunction in source order. The left operand must resolve
 * its column and slot before the right descriptor is read. Publish neither value if
 * a getter fails. Only changed children require a new parent.
 */
@PublishedApi
internal fun <S : KPojo, R : KPojo, C : KPojo> SelectClause<S, R, C>.bindWhere(
    predicate: SqlExpr.Binary, firstName: String, firstValue: Any, source: KType,
    secondName: String, secondValue: Any
): SelectClause<S, R, C> {
    context.withSourceScope {
        val binding = context.sourceBinding
        val slots = SqlSlotBindings()
        val first = predicate.left as SqlExpr.Binary
        val second = predicate.right as SqlExpr.Binary
        require(predicate.operator === SqlBinaryOperator.And || predicate.operator === SqlBinaryOperator.Or)
        require(first.operator !is SqlBinaryOperator.UnsafeCustom && second.operator !is SqlBinaryOperator.UnsafeCustom)
        val left = slots.bindColumn(binding, first, compiledColumn(pojo, firstName), firstValue, source)
        val right = slots.bindColumn(binding, second, compiledColumn(pojo, secondName), secondValue, source)
        context.captureSlotCondition(predicate.withOperands(left, right), slots)
    }
    return this
}

/**
 * Bind one leaf inside the original callback. Read the live column after the Kotlin
 * RHS, exactly as compiledColumnComparison does. Each leaf carries its own source
 * type and slot, including when neighboring comparisons use different Kotlin types.
 */
@PublishedApi
internal fun bindColumnComparison(
    scope: KTableForCondition<*>, predicate: SqlExpr.Binary,
    owner: KPojo, name: String, value: Any?, source: KType
): SqlExpr.Binary {
    require(predicate.operator !is SqlBinaryOperator.UnsafeCustom)
    val field = compiledColumn(owner, name)
    return scope.compiledSqlSlots.bindColumn(scope.sourceBinding, predicate, field, value, source)
}

/** A named comparison evaluates the field before its RHS and keeps the callback's suffix allocator. */
@PublishedApi
internal fun bindFieldComparison(
    scope: KTableForCondition<*>, predicate: SqlExpr.Binary, field: Field, value: Any
): SqlExpr.Binary {
    require(predicate.operator !is SqlBinaryOperator.UnsafeCustom)
    val key = scope.recordComparisonParameter(field, value, predicate.operator)
    return predicate.bindNamed(scope.sourceBinding, field, key)
}

/**
 * IR emits one call per logical parent after evaluating its children in source order.
 * A missing condition disappears, while SQL FALSE remains an ordinary operand. Compare
 * only the immediate child references, never rescan a subtree or look up another AST.
 */
@PublishedApi
internal fun bindLogicalPredicate(
    predicate: SqlExpr.Binary, left: SqlExpr?, right: SqlExpr?
): SqlExpr? {
    require(predicate.operator === SqlBinaryOperator.And || predicate.operator === SqlBinaryOperator.Or)
    if (left == null) return right
    if (right == null) return left
    return predicate.withOperands(left, right)
}

/** Runtime renames, rebased slots or omitted inputs rebuild only the affected path. */
private fun SqlExpr.Binary.withOperands(lhs: SqlExpr, rhs: SqlExpr): SqlExpr.Binary =
    if (left === lhs && right === rhs) this else copy(left = lhs, right = rhs)

/**
 * Bind a typed leaf against this invocation's source and conversion policy.
 * Equality with null changes the SQL shape and has no parameter. Other operators
 * retain a typed slot even when the supplied Kotlin value happens to be null.
 */
private fun SqlSlotBindings.bindColumn(
    binding: SourceBinding?, predicate: SqlExpr.Binary, field: Field, value: Any?, source: KType
): SqlExpr.Binary {
    val bound = binding?.bindField(field) ?: field
    val table = binding.comparisonTableName(field, bound)
    val column = predicate.left.resolveColumn(table, binding?.columnName(bound) ?: bound.columnName)
    if (value == null) {
        val operator = predicate.operator
        if (operator === SqlBinaryOperator.Equal || operator === SqlBinaryOperator.NotEqual) {
            return SqlExpr.Binary(column, SqlBinaryOperator.Is(operator === SqlBinaryOperator.NotEqual), SqlExpr.NullLiteral)
        }
    }
    // A routed column and a rebased placeholder can change together. Publish
    // both in a single copy, preserving the compiler's node on the common path.
    val parameter = predicate.right as SqlExpr.Parameter
    val original = parameter.parameter as SqlParameter.SlotRef
    val slot = bindOperandValue(original, value, bound, source, null)
    return predicate.withOperands(column, if (slot === original) parameter else SqlExpr.Parameter(slot))
}

/** Preserve the public patch name, including Min/Max suffixes and a runtime rename. */
private fun SqlExpr.Binary.bindNamed(binding: SourceBinding?, field: Field, key: String): SqlExpr.Binary {
    val table = if (binding != null) binding.columnTableName(field) else field.tableName.takeIf { it.isNotBlank() }
    val column = left.resolveColumn(table, binding?.columnName(field) ?: field.columnName)
    val parameter = right as SqlExpr.Parameter
    val value = if (!parameter.expandAsList && (parameter.parameter as? SqlParameter.Named)?.name == key) parameter
    else SqlExpr.Parameter(SqlParameter.Named(key))
    return withOperands(column, value)
}

/**
 * Retain the original ordering node and the live field used by cursor pagination.
 * A generated sort receiver may differ from the source entity. Recheck the source
 * after its getter runs, since a correlated query can introduce a new alias.
 */
@PublishedApi
internal fun <S : KPojo, R : KPojo, C : KPojo> SelectClause<S, R, C>.bindOrder(
    order: SqlOrderingItem, name: String
): SelectClause<S, R, C> {
    context.withSourceScope {
        val binding = context.sourceBinding
        require(order.nullsOrdering == null)
        val field = compiledColumn(context.receiverPojo, name)
        val bound = binding.bindField(field)
        val qualifier = if (binding.derived) binding.alias else null
        val column = order.expr.resolveColumn(qualifier, binding.columnName(bound))
        val syntax = if (column === order.expr) order else order.copy(expr = column)
        val live = context.sourceBinding.bindField(field)
        context.orderByItems = listOf(SelectOrderItem.FieldItem(live, checkNotNull(order.ordering), column, syntax))
    }
    return this
}

/**
 * Bind the single source property in groupBy { it.region }. Capture the binding before the
 * getter runs, just like the callback. Recheck the live alias afterwards in case a nested
 * query qualified the source. The normal path retains the entire compiler-owned group.
 */
@PublishedApi
internal fun <S : KPojo, R : KPojo, C : KPojo> SelectClause<S, R, C>.bindGroup(
    group: SqlGroup, name: String
): SelectClause<S, R, C> {
    context.withSourceScope {
        val binding = context.sourceBinding
        val field = compiledColumn(pojo, name)
        val bound = binding.bindField(field)
        val qualifier = if (binding.derived) binding.alias else null
        val original = (group.items.single() as SqlGroupingItem.Expr).item
        val column = original.resolveColumn(qualifier, binding.columnName(bound))
        val key = context.groupColumn(column, field)
        context.grouping = if (key === original) group else group.copy(items = listOf(SqlGroupingItem.Expr(key)))
    }
    return this
}

@PublishedApi
internal fun <S : KPojo, R : Any> ConstructorSelectClause<S, R>.bindGroup(
    group: SqlGroup, name: String
): ConstructorSelectClause<S, R> = apply { query.bindGroup(group, name) }

/** Never retain caller-owned identifier parts, even if the display names currently match. */
internal fun SqlExpr.resolveColumn(table: String?, name: String): SqlExpr.Column {
    if (this is SqlExpr.Column && tableName == table && columnName == name && identifier.isFrozenLabel(name)) {
        val matchesTable = if (table == null) qualifier == null else qualifier?.isFrozenLabel(table) == true
        if (matchesTable) return this
    }
    return snapshotColumn(table, name)
}

/** Constructor queries keep their mapper and expose only the underlying clause to binding. */
@PublishedApi
internal fun <S : KPojo, R : Any> ConstructorSelectClause<S, R>.bindWhere(
    predicate: SqlExpr.Binary, name: String, value: Any, source: KType?
): ConstructorSelectClause<S, R> = apply { query.bindWhere(predicate, name, value, source) }

@PublishedApi
internal fun <S : KPojo, R : Any> ConstructorSelectClause<S, R>.bindWhere(
    predicate: SqlExpr.Binary, firstName: String, firstValue: Any, source: KType,
    secondName: String, secondValue: Any
): ConstructorSelectClause<S, R> = apply {
    query.bindWhere(predicate, firstName, firstValue, source, secondName, secondValue)
}

@PublishedApi
internal fun <S : KPojo, R : Any> ConstructorSelectClause<S, R>.bindOrder(
    order: SqlOrderingItem, name: String
): ConstructorSelectClause<S, R> = apply { query.bindOrder(order, name) }
