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
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull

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
    val lambda = constructorLambda(source) ?: return null
    val calls = lambda.constructorRecorders() ?: return null
    val items = ArrayList<Pair<String, StaticQueryAst>>(calls.size)
    for (call in calls) {
        if (!call.appendArguments(entity, lambda, items)) return null
    }
    return if (validPositions(items)) items else null
}

/** The constructor mapper reads the entity bound to this selection lambda. */
private fun IrCall.constructorLambda(source: IrType): IrSimpleFunction? {
    val lambda = (arguments[1] as? IrFunctionExpression)?.function ?: return null
    val parameters = lambda.parameters
    if (parameters.size != 2 || parameters[0].type.classFqName != KTableForSelectFqName ||
        parameters[1].type != source
    ) return null
    return lambda
}

/**
 * Every recorder must use the current scope. Only an argument-free SQL function can omit
 * the row parameter. No partially built list is published when any recorder fails to match.
 */
private fun IrCall.appendArguments(
    entity: IrClass,
    lambda: IrSimpleFunction,
    items: MutableList<Pair<String, StaticQueryAst>>
): Boolean {
    if (arguments.isEmpty() || !reads(0, lambda.parameters[0])) return false
    val inputs = Inputs(this, entity)
    if (matches(CompiledHelper.PROJECT_NULLARY_FUNCTION, 4)) {
        items += nullaryArgument(inputs) ?: return false
        return true
    }
    if (arguments.size < 2 || !reads(1, lambda.parameters[1])) return false
    return appendRowArguments(inputs, items)
}

/** A paired recorder supplies two adjacent positions. Resolve each label independently. */
private fun IrCall.appendRowArguments(inputs: Inputs, items: MutableList<Pair<String, StaticQueryAst>>): Boolean {
    when {
        matches(CompiledHelper.PROJECT_PAIR, 8) -> {
            items += column(inputs, 2) ?: return false
            items += column(inputs, 5) ?: return false
        }
        isProjectionColumn() -> items += column(inputs, 2) ?: return false
        matches(CompiledHelper.PROJECT_FUNCTION, 7) -> items += aggregateArgument(inputs) ?: return false
        else -> return false
    }
    return true
}

/** An empty source name tells the runtime that this position needs no descriptor lookup. */
private fun IrCall.nullaryArgument(inputs: Inputs): Pair<String, StaticQueryAst>? {
    val name = text(1) ?: return null
    val label = text(2) ?: return null
    if (name !in staticNullaryFunctions || !inputs.site(3)) return null
    return "" to StaticQueryAst.NullaryProjection(name, label)
}

/** Only a known unary aggregate over a single physical column has this shape. */
private fun IrCall.aggregateArgument(inputs: Inputs): Pair<String, StaticQueryAst>? {
    val property = text(2) ?: return null
    val name = text(3) ?: return null
    val label = text(4) ?: return null
    if (name !in aggregates || !inputs.site(5) ||
        (arguments[6] as? IrConst)?.value != PROJECTION_FUNCTION_SHAPE
    ) return null
    val column = inputs.column(property) ?: return null
    return property to StaticQueryAst.UnaryProjection(name, column, label)
}

/** The mapper reads by index. Reject duplicate, reordered or oversized argument sequences. */
private fun validPositions(items: List<Pair<String, StaticQueryAst>>): Boolean {
    if (items.size !in 1..StaticQueryFields.MAX_INITIALIZER_UNITS) return false
    for (index in items.indices) {
        val label = when (val node = items[index].second) {
            is StaticQueryAst.Projection -> node.name
            is StaticQueryAst.NullaryProjection -> node.alias
            is StaticQueryAst.UnaryProjection -> node.alias
            else -> return false
        }
        if (label != constructorArgumentLabel(index + 1)) return false
    }
    return true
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
            if (!isFinalReturn(statement, index, statements.lastIndex)) return null
            val result = statement.value
            if (result.isNeutralResult()) continue
            result
        } else statement
        calls += value.recorderCall() ?: return null
    }
    return calls
}

/** Neither an early return nor an exit targeting an enclosing function can be removed. */
private fun IrSimpleFunction.isFinalReturn(exit: IrReturn, position: Int, last: Int): Boolean =
    exit.returnTargetSymbol == symbol && position == last
