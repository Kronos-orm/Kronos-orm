/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.compiler.fir.dsl.function

import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.stringLiteralValue
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression

/**
 * For lower(user.name), both compiledFunction("lower", column) and its cached overload
 * describe the same operands. Preserve the original name expression so each caller
 * can apply its existing literal rules without evaluating a user expression.
 */
internal class CompiledFunctionArguments(val name: FirExpression, val values: List<FirExpression>) {
    /** Nested functions and multi-argument SQL must retain the general expression tree. */
    fun singleColumn(): FirFunctionCall? = values.singleOrNull()?.columnHelper()

    /** Projection labels may be wrapped in FIR statements that still resolve to literal strings. */
    fun projectionColumn(): CompiledColumn? {
        val arguments = singleColumn()?.argumentList?.arguments ?: return null
        val owner = arguments.firstOrNull() ?: return null
        val name = arguments.getOrNull(1)?.stringLiteralValue() ?: return null
        return CompiledColumn(owner, name)
    }
}

/**
 * Decode only resolved Kronos helper symbols. The cached overload adds a call-site id
 * before the SQL name, and both forms store the actual SQL operands in the next vararg.
 */
internal fun FirFunctionCall.compiledFunctionArguments(): CompiledFunctionArguments? {
    val nameIndex = when (callable()?.callableId?.asSingleFqName()) {
        CompiledHelper.FUNCTION.fqName -> 0
        CompiledHelper.CACHED_FUNCTION.fqName -> 1
        else -> return null
    }
    val arguments = argumentList.arguments
    val name = arguments.getOrNull(nameIndex) ?: return null
    val values = arguments.getOrNull(nameIndex + 1) as? FirVarargArgumentsExpression ?: return null
    return CompiledFunctionArguments(name, values.arguments)
}
