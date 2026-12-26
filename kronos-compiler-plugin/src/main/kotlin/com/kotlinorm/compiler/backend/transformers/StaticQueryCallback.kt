/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.name.FqName

/** The original arguments stay in FIR for diagnostics. Only a closed recorder can replace the lambda. */
internal class StaticQueryCallback private constructor(
    val function: IrSimpleFunction,
    val recorder: IrCall
) {
    val scope get() = function.parameters[0]
    val row get() = function.parameters[1]

    /**
     * An immutable input can cross the field read. In particular, compiledFieldFilter
     * normally resolves the field before reading its RHS. A getter, mutable capture,
     * smart cast, delegated property or value owned by this callback must stay there.
     */
    fun fixed(expression: IrExpression?): Boolean {
        if (expression is IrConst) return expression.value != null
        val read = expression as? IrGetValue ?: return false
        val declaration = read.symbol.owner
        if (declaration.type != read.type || read.type.isNullable()) return false
        return when (declaration) {
            is IrValueParameter -> declaration.kind == IrParameterKind.Regular && declaration !== row && declaration !== scope
            is IrVariable -> !declaration.isVar && !declaration.isLateinit && declaration.initializer != null &&
                declaration.endOffset in 0..function.startOffset
            else -> false
        }
    }

    companion object {
        fun match(call: IrCall, scopeType: FqName): StaticQueryCallback? {
            if (call.arguments.size != 2 || call.arguments[0] == null) return null
            val lambda = (call.arguments[1] as? IrFunctionExpression)?.function ?: return null
            if (lambda.parameters.size != 2 || lambda.parameters[0].type.classFqName != scopeType) return null
            val recorder = lambda.soleRecorder() ?: return null
            if (recorder.arguments.isEmpty() || !recorder.reads(0, lambda.parameters[0])) return null
            return StaticQueryCallback(lambda, recorder)
        }
    }
}

internal fun IrCall.matches(helper: CompiledHelper, count: Int) =
    symbol.owner.kotlinFqName == helper.fqName && arguments.size == count && arguments.none { it == null }

internal fun IrCall.reads(index: Int, parameter: IrValueParameter) =
    (arguments[index] as? IrGetValue)?.symbol == parameter.symbol

internal fun IrCall.text(index: Int) = (arguments[index] as? IrConst)?.value as? String

/** A direct field must read the current row, never a captured or correlated owner. */
internal fun IrExpression?.recordedField(row: IrValueParameter): IrCall? {
    val field = this as? IrCall ?: return null
    return field.takeIf { it.matches(CompiledHelper.COLUMN, 2) && it.reads(0, row) && it.text(1) != null }
}

/**
 * FIR may return the recorder itself, or discard its result and return a neutral null or
 * Unit for a more precise callback type. Strip only the compiler's implicit discard.
 * A cast, expression before the recorder, or return targeting another function must run.
 */
private fun IrSimpleFunction.soleRecorder(): IrCall? {
    val statements = (body as? IrBlockBody)?.statements ?: return null
    if (statements.size == 2) {
        val exit = statements.last() as? IrReturn ?: return null
        if (exit.returnTargetSymbol != symbol) return null
        when (val unused = exit.value) {
            is IrConst -> if (unused.value != null) return null
            is IrGetObjectValue -> if (!unused.type.isUnit()) return null
            else -> return null
        }
    } else if (statements.size != 1) return null

    val first = statements.first()
    return when {
        first is IrCall -> first
        first is IrReturn && first.returnTargetSymbol == symbol -> first.value as? IrCall
        first is IrTypeOperatorCall && first.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT ->
            first.argument as? IrCall
        else -> null
    }
}
