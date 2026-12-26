/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.bindScalarComparison
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import kotlin.reflect.KType

/** Generated calls share only the declared Kotlin type, never the Codec selected for a value. */
fun compiledIntSource(): KType = SqlValueTypes.int
fun compiledLongSource(): KType = SqlValueTypes.long
fun compiledStringSource(): KType = SqlValueTypes.string
fun compiledBooleanSource(): KType = SqlValueTypes.boolean

/** A direct comparison has one slot and no SQL function or static value-class descriptor. */
fun compiledColumnComparison(
    scope: KTableForCondition<*>, site: String, operator: SqlBinaryOperator,
    owner: KPojo, name: String, value: Any?, source: KType
): SqlExpr {
    val slots = scope.compiledSqlSlots
    val binding = scope.sourceBinding
    require(operator !is SqlBinaryOperator.UnsafeCustom)
    return slots.bindScalarComparison(
        binding, site, COMPARISON_SHAPE, operator, compiledColumn(owner, name), value, source, sourceTypeInfo = null
    )
}

/** A single comparison captured for an execution. Only the value-free SQL node can be cached. */
class CompiledColumnOperand internal constructor(
    internal val site: String,
    internal val operator: SqlBinaryOperator,
    internal val name: String,
    internal val value: Any?
)

/** Static query lowering consumes this call directly. Dynamic callbacks retain the operand until binding. */
fun compiledColumnOperand(site: String, operator: SqlBinaryOperator, name: String, value: Any?): CompiledColumnOperand {
    require(operator !is SqlBinaryOperator.UnsafeCustom)
    return CompiledColumnOperand(site, operator, name, value)
}

/**
 * Record both comparisons as a single callback condition, even for a shared call site.
 * FIR passes stable inputs, but each field lookup must happen in source order because
 * a custom provider can return different metadata on the second read.
 */
fun compiledColumnPairFilter(
    scope: KTableForCondition<*>, site: String, connective: SqlBinaryOperator, owner: KPojo,
    left: CompiledColumnOperand, source: KType, right: CompiledColumnOperand
): Boolean? {
    val slots = scope.compiledSqlSlots
    val binding = scope.sourceBinding
    require(connective === SqlBinaryOperator.And || connective === SqlBinaryOperator.Or)
    val pair = CompiledSqlAstCache.scalarPairCandidate(site, connective)
    val first = slots.bindScalarComparison(
        binding, left.site, COMPARISON_SHAPE, left.operator, compiledColumn(owner, left.name), left.value, source,
        sourceTypeInfo = null, functionName = null, paired = true, candidate = pair?.left
    )
    val second = slots.bindScalarComparison(
        binding, right.site, COMPARISON_SHAPE, right.operator, compiledColumn(owner, right.name), right.value, source,
        sourceTypeInfo = null, functionName = null, paired = true, candidate = pair?.right
    )
    // Publish only after both operands have resolved their actual slots and columns.
    val predicate = if (pair != null && pair.left === first && pair.right === second) {
        pair
    } else {
        CompiledSqlAstCache.storeScalarPair(site, connective, first, second)
    }
    scope.addCondition(predicate)
    return null
}

/** Only the complete callback result is recorded. Nested comparisons return their own SQL node. */
fun compiledColumnFilter(
    scope: KTableForCondition<*>, site: String, operator: SqlBinaryOperator,
    owner: KPojo, name: String, value: Any?, source: KType
): Boolean? {
    scope.addCondition(compiledColumnComparison(scope, site, operator, owner, name, value, source))
    return null
}

/** Keep the field argument before the RHS, including a getter that edits the live model. */
fun compiledFieldFilter(
    scope: KTableForCondition<*>, site: String, operator: SqlBinaryOperator, field: Field, value: Any
): Boolean? {
    scope.addCondition(compiledFieldComparison(scope, site, operator, field, value))
    return null
}

/** Range endpoints and gated predicates have already bound their parameters in source order. */
fun compiledLogicalFilter(
    scope: KTableForCondition<*>, site: String, operator: SqlBinaryOperator, left: SqlExpr?, right: SqlExpr?
): Boolean? {
    scope.addCondition(compiledLogicalPredicate(site, operator, left, right))
    return null
}

/** A single unaliased projection needs only its source property and fallback column site. */
fun compiledProjectField(scope: KTableForSelect<*>, owner: KPojo, name: String, site: String): Any? {
    scope.addCompiledColumn(owner, name, "", site, COLUMN_SHAPE)
    return null
}

/** Reuse the callback row, resolving each field independently even for repeated constructor arguments. */
fun compiledProjectPair(
    scope: KTableForSelect<*>, owner: KPojo,
    first: String, firstLabel: String, firstSite: String,
    second: String, secondLabel: String, secondSite: String
): Any? {
    scope.addCompiledColumn(owner, first, firstLabel, firstSite, COLUMN_SHAPE)
    scope.addCompiledColumn(owner, second, secondLabel, secondSite, COLUMN_SHAPE)
    return null
}

private const val COLUMN_SHAPE = 0x0001_0002L
private const val COMPARISON_SHAPE = 0x0001_0001L
