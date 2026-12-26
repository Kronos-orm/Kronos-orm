/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.resolvedType

/**
 * For two fixed scalars, both source values can be passed to a single recorder.
 * Keep the operand expression in its original lexical scope. Only reads of the
 * same row parameter and immutable local values may move before a field lookup.
 */
internal fun FirRuntimeCalls.columnPairFilter(
    origin: FirExpression, logical: List<FirExpression>
): FirFunctionCall? {
    if (logical.size != 4) return null
    val start = origin.source?.startOffset ?: return null
    val left = logical[2].directComparison(start) ?: return null
    val right = logical[3].directComparison(start) ?: return null
    if (left.row.callable() !== right.row.callable() || left.value.resolvedType != right.value.resolvedType) return null
    return emit(
        origin, CompiledHelper.COLUMN_PAIR_FILTER, left.scope, logical[0], logical[1], left.row,
        operand(origin, left) ?: return null, left.type, operand(origin, right) ?: return null
    )
}

private fun FirRuntimeCalls.operand(origin: FirExpression, input: DirectComparison): FirFunctionCall? =
    emit(origin, CompiledHelper.COLUMN_OPERAND, input.site, input.operator, input.name, input.value)

private class DirectComparison(
    val scope: FirExpression, val site: FirExpression, val operator: FirExpression,
    val row: FirPropertyAccessExpression, val name: FirExpression, val value: FirExpression, val type: FirExpression
)

/** Match only this plugin's direct comparison ABI with an exact, non-null shared KType. */
private fun FirExpression.directComparison(start: Int): DirectComparison? {
    val call = this as? FirFunctionCall ?: return null
    if (call.callable()?.callableId?.asSingleFqName() != CompiledHelper.COLUMN_COMPARISON.fqName) return null
    val args = call.argumentList.arguments
    if (args.size != 7) return null
    val row = args[3] as? FirPropertyAccessExpression ?: return null
    if (row.callable() !is FirValueParameterSymbol || !args[5].isFixedInput(start)) return null
    if (!args[6].isScalarSource()) return null
    return DirectComparison(args[0], args[1], args[2], row, args[4], args[5], args[6])
}

/** Only the four generated, non-null scalar sources can move with the captured value. */
private fun FirExpression.isScalarSource(): Boolean {
    val source = this as? FirFunctionCall ?: return false
    return when (source.callable()?.callableId?.asSingleFqName()) {
        CompiledHelper.INT_SOURCE.fqName, CompiledHelper.LONG_SOURCE.fqName,
        CompiledHelper.STRING_SOURCE.fqName, CompiledHelper.BOOLEAN_SOURCE.fqName -> true
        else -> false
    }
}

/** A smart cast, delegated val, receiver access, or nested initializer can observe earlier binding. */
private fun FirExpression.isFixedInput(start: Int): Boolean {
    val access = this as? FirPropertyAccessExpression ?: return false
    if (access.explicitReceiver != null || access.dispatchReceiver != null || access.extensionReceiver != null) return false
    val symbol = access.callable() ?: return false
    if (symbol.resolvedReturnType != access.resolvedType) return false
    if (symbol is FirValueParameterSymbol) return true
    val property = (symbol as? FirPropertySymbol)?.fir ?: return false
    return property.isLocal && !property.isVar && property.delegate == null &&
        property.initializer != null && (property.source?.endOffset ?: return false) in 0..start
}
