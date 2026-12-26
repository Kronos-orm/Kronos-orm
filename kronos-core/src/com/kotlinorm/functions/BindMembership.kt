/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.isEmptyArrayOrCollection
import com.kotlinorm.beans.dsl.listParameterBaseName
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.ConstructorSelectClause
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.qualifySourceAliasIfPresent
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter

/**
 * Bind the compiler's immutable IN expression to the current source and parameter map.
 * Only a nonempty collection or array supplies the expanding placeholder. Snapshot
 * a one-shot iterable once before applying the ordinary empty-input policy.
 */
@PublishedApi
internal fun <S : KPojo, R : KPojo, C : KPojo> SelectClause<S, R, C>.bindWhere(
    predicate: SqlExpr.In, name: String, values: Any
): SelectClause<S, R, C> {
    context.withSourceScope {
        val binding = context.sourceBinding
        val operation = context.operationType
        // Resolve the row before calling a user-defined iterator or Collection.isEmpty().
        val field = compiledColumn(pojo, name)
        val captured = values.membershipValues()
        val empty = captured.isEmptyArrayOrCollection()
        if (empty || operation != KOperationType.SELECT) {
            val scope = KTableForCondition<S>(binding)
            scope.sourceValues = context.sourceValues
            scope.operationType = operation
            // A write-select needs the regular allocator even for a single nonempty list.
            val condition = if (empty) scope.inConditionExpr(field, null, predicate.withNot, captured) else {
                val key = scope.recordListParameter(field, captured)
                predicate.forSource(binding.columnTableName(field), binding.columnName(field), key)
            }
            scope.addCondition(condition)
            context.capturePredicate(scope, false)
        } else {
            // Keep the public name and metadata read order of compiledFieldMembership.
            val compiled = predicate.expandingName()
            val key = field.listParameterBaseName(compiled)
            val bound = predicate.forSource(binding.columnTableName(field), binding.columnName(field), key, compiled)
            val qualified = bound.qualifySourceAliasIfPresent(context.sourceTableAlias)
            context.captureNamedPredicate(qualified, key, captured, field)
        }
    }
    return this
}

/** Bind the source side only. The constructor's column labels and result type stay intact. */
@PublishedApi
internal fun <S : KPojo, R : Any> ConstructorSelectClause<S, R>.bindWhere(
    predicate: SqlExpr.In, name: String, values: Any
): ConstructorSelectClause<S, R> {
    query.bindWhere(predicate, name, values)
    return this
}

/**
 * Bind an IN leaf without adding it as an independent WHERE condition. A one-shot
 * iterable is captured once. Empty and null values retain the callback's own
 * missing-value policy, so its parent can distinguish an absent leaf from FALSE.
 */
@PublishedApi
internal fun bindFieldMembership(
    scope: KTableForCondition<*>, predicate: SqlExpr.In, field: Field, input: Any?
): SqlExpr? {
    if (input == null || !input.isListInput()) return scope.inConditionExpr(field, null, predicate.withNot, input)
    val values = input.membershipValues()
    if (values.isEmptyArrayOrCollection()) return scope.inConditionExpr(field, null, predicate.withNot, values)
    val key = scope.recordListParameter(field, values)
    val binding = scope.sourceBinding
    val table = if (binding != null) binding.columnTableName(field) else field.tableName.takeIf { it.isNotBlank() }
    return predicate.forSource(table, binding?.columnName(field) ?: field.columnName, key)
}

/** A scalar or a multi-operand IN cannot stand in for one expanding parameter. */
private fun SqlExpr.In.expandingName(): String? {
    val item = (`in` as? SqlInRightOperand.Values)?.items?.singleOrNull() as? SqlExpr.Parameter
    return if (item?.expandAsList == true) (item.parameter as? SqlParameter.Named)?.name else null
}

/**
 * Runtime routing, derived outputs and naming rules can independently replace either
 * operand. Rebuild only the changed side and never mutate the shared compiler constant.
 */
private fun SqlExpr.In.forSource(
    table: String?, column: String, key: String, compiled: String? = expandingName()
): SqlExpr.In {
    val left = expr.resolveColumn(table, column)
    val right = if (compiled == key) {
        `in`
    } else {
        SqlInRightOperand.Values(listOf(SqlExpr.Parameter(SqlParameter.Named(key), expandAsList = true)))
    }
    return if (left === expr && right === `in`) this else SqlExpr.In(left, right, withNot)
}
