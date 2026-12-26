/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.generators.StaticQueryFields
import com.kotlinorm.compiler.backend.transformers.StaticQueryLowering.Inputs
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KTableForSelectFqName
import com.kotlinorm.compiler.utils.constructorArgumentLabel
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isUnit

private const val PROJECTION_FUNCTION_SHAPE = 0x0001_0006L
private val aggregates = setOf("count", "sum", "avg", "min", "max")

/**
 * Recognize e.g. Summary(it.region, count() as Long). Only the exact sequence FIR emits for
 * the constructor can disappear. No captured receiver, conditional, default value expression
 * or user statement may be evaluated in the static initializer or skipped by this lowering.
 */
internal fun IrCall.constructorColumns(source: IrType): List<Pair<String, StaticQueryAst>>? {
    val entity = source.classOrNull?.owner ?: return null
    if (!entity.canResolvePhysicalColumns()) return null
    val lambda = (arguments[1] as? IrFunctionExpression)?.function ?: return null
    val parameters = lambda.parameters
    if (parameters.size != 2 || parameters[0].type.classFqName != KTableForSelectFqName ||
        parameters[1].type != source
    ) return null
    val calls = lambda.constructorRecorders() ?: return null
    val items = ArrayList<Pair<String, StaticQueryAst>>(calls.size)
    for (call in calls) {
        if (call.arguments.isEmpty() || !call.reads(0, parameters[0])) return null
        val inputs = Inputs(call, entity)
        // Only nullary functions lack an owner. All other recorders must read the lambda row.
        if (call.matches(CompiledHelper.PROJECT_NULLARY_FUNCTION, 4)) {
            val name = call.text(1) ?: return null
            val label = call.text(2) ?: return null
            if (name !in staticNullaryFunctions || !inputs.site(3)) return null
            items += "" to StaticQueryAst.NullaryProjection(name, label)
            continue
        }
        if (call.arguments.size < 2 || !call.reads(1, parameters[1])) return null
        when {
            call.matches(CompiledHelper.PROJECT_PAIR, 8) -> {
                items += call.column(inputs, 2) ?: return null
                items += call.column(inputs, 5) ?: return null
            }
            call.matches(CompiledHelper.PROJECT_COLUMN, 6) -> {
                if ((call.arguments[5] as? IrConst)?.value != PROJECTION_COLUMN_SHAPE) return null
                items += call.column(inputs, 2) ?: return null
            }
            call.matches(CompiledHelper.PROJECT_FUNCTION, 7) -> {
                val property = call.text(2) ?: return null
                val name = call.text(3) ?: return null
                val label = call.text(4) ?: return null
                if (name !in aggregates || !inputs.site(5) ||
                    (call.arguments[6] as? IrConst)?.value != PROJECTION_FUNCTION_SHAPE
                ) return null
                items += property to StaticQueryAst.UnaryProjection(name, inputs.column(property) ?: return null, label)
            }
            else -> return null
        }
    }
    // The mapper reads by index. Reject any label that could cause a duplicate or a reordered argument.
    if (items.size !in 1..StaticQueryFields.MAX_INITIALIZER_UNITS) return null
    for (index in items.indices) {
        val label = when (val node = items[index].second) {
            is StaticQueryAst.Projection -> node.name
            is StaticQueryAst.NullaryProjection -> node.alias
            is StaticQueryAst.UnaryProjection -> node.alias
            else -> return null
        }
        if (label != constructorArgumentLabel(index + 1)) return null
    }
    return items
}

/** Preserve the Kotlin property name independently of the SQL column and DTO output label. */
private fun IrCall.column(inputs: Inputs, index: Int): Pair<String, StaticQueryAst>? {
    val name = text(index) ?: return null
    val label = text(index + 1) ?: return null
    if (!inputs.site(index + 2)) return null
    return name to StaticQueryAst.Projection(inputs.column(name) ?: return null, label)
}

/**
 * FIR can return the last recorder, or discard its value and return null or Unit. Unwrap only
 * that final local return and implicit Unit coercion. Early returns, casts and locals are effects.
 */
private fun IrSimpleFunction.constructorRecorders(): List<IrCall>? {
    val statements = (body as? IrBlockBody)?.statements ?: return null
    val calls = ArrayList<IrCall>(statements.size)
    for ((index, statement) in statements.withIndex()) {
        val value = if (statement is IrReturn) {
            if (statement.returnTargetSymbol != symbol || index != statements.lastIndex) return null
            val result = statement.value
            if (result is IrConst && result.value == null || result is IrGetObjectValue && result.type.isUnit()) continue
            result
        } else statement
        calls += when {
            value is IrCall -> value
            value is IrTypeOperatorCall && value.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT ->
                value.argument as? IrCall ?: return null
            else -> return null
        }
    }
    return calls
}
