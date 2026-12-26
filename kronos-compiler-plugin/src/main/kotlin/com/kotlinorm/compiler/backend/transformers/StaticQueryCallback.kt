/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.ir.IrStatement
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
            is IrValueParameter -> isCapturedParameter(declaration)
            is IrVariable -> isInitializedCapture(declaration)
            else -> false
        }
    }

    /** The row and scope cease to exist when the callback is removed. */
    private fun isCapturedParameter(parameter: IrValueParameter): Boolean =
        parameter.kind == IrParameterKind.Regular && parameter !== row && parameter !== scope

    /** Keep delegated, uninitialized and callback-local reads inside their original scope. */
    private fun isInitializedCapture(variable: IrVariable): Boolean {
        if (variable.isVar || variable.isLateinit || variable.initializer == null) return false
        return variable.endOffset in 0..function.startOffset
    }

    companion object {
        /** A matching callback must record directly on its own DSL receiver. */
        fun match(call: IrCall, scopeType: FqName): StaticQueryCallback? {
            val lambda = call.selectionLambda(scopeType) ?: return null
            val recorder = lambda.soleRecorder() ?: return null
            if (recorder.arguments.isEmpty() || !recorder.reads(0, lambda.parameters[0])) return null
            return StaticQueryCallback(lambda, recorder)
        }

        /** Ignore overloads with extra arguments or a callback for a different DSL. */
        private fun IrCall.selectionLambda(scopeType: FqName): IrSimpleFunction? {
            if (arguments.size != 2 || arguments[0] == null) return null
            val lambda = (arguments[1] as? IrFunctionExpression)?.function ?: return null
            if (lambda.parameters.size != 2 || lambda.parameters[0].type.classFqName != scopeType) return null
            return lambda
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

/** A callback can return its recorder directly, or discard the result and return null or Unit. */
private fun IrSimpleFunction.soleRecorder(): IrCall? {
    val statements = (body as? IrBlockBody)?.statements ?: return null
    when (statements.size) {
        1 -> Unit
        2 -> if (!isNeutralExit(statements.last() as? IrReturn)) return null
        else -> return null
    }
    val first = statements.first()
    return if (first is IrReturn && first.returnTargetSymbol == symbol) {
        first.value as? IrCall
    } else first.recorderCall()
}

/** Only a local return of a neutral value can be dropped without changing control flow. */
private fun IrSimpleFunction.isNeutralExit(exit: IrReturn?): Boolean =
    exit != null && exit.returnTargetSymbol == symbol && exit.value.isNeutralResult()

internal fun IrExpression.isNeutralResult(): Boolean =
    this is IrConst && value == null || this is IrGetObjectValue && type.isUnit()

/** Strip only the implicit Unit coercion. A user cast must still run. */
internal fun IrStatement.recorderCall(): IrCall? = when {
    this is IrCall -> this
    this is IrTypeOperatorCall && operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT -> argument as? IrCall
    else -> null
}
