/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.transformers.StaticQueryLowering.Inputs
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KPojoFqName
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSelectFqName
import com.kotlinorm.compiler.utils.StringFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

internal const val PROJECTION_COLUMN_SHAPE = 0x0001_0002L
internal val staticNullaryFunctions = setOf("count", "pi", "rand")

/** A single-column recorder must carry the shape code emitted for physical projections. */
internal fun IrCall.isProjectionColumn(): Boolean =
    matches(CompiledHelper.PROJECT_COLUMN, 6) && (arguments[5] as? IrConst)?.value == PROJECTION_COLUMN_SHAPE

internal val projectionRecorders = setOf(
    CompiledHelper.PROJECT_PAIR.fqName.shortName(), CompiledHelper.PROJECT_COLUMN.fqName.shortName()
)

/**
 * For select { Card(it.id, it.label) }, replace the pair recorder with two
 * ordered calls to the existing field collector. Each receives its own frozen
 * select item, including the constructor argument label. Wider constructors
 * already contain one recorder per column and share this lowering.
 */
internal class StaticProjectionPairLowering(
    private val context: IrPluginContext,
    private val emitter: StaticQueryAstEmitter
) {
    /**
     * Restrict duplication to immutable callback parameters. A property access,
     * local variable, correlated source or dynamic alias must run exactly as FIR
     * emitted it. Validate both columns before publishing either candidate.
     */
    fun lower(file: IrFile, call: IrCall): IrExpression? {
        val pair = call.matches(CompiledHelper.PROJECT_PAIR, 8)
        if (!pair && !call.isProjectionColumn()) return null
        val lambda = call.selectionScope() ?: return null
        val source = lambda.parameters[1].type.classOrNull?.owner ?: return null
        if (!source.canResolvePhysicalColumns()) return null
        val target = collector ?: return null
        return emitColumns(file, call, lambda, target, Inputs(call, source), pair)
    }

    /** Both arguments must be direct reads from the same selection lambda. */
    private fun IrCall.selectionScope(): IrSimpleFunction? {
        val scope = parameter(0) ?: return null
        val owner = parameter(1) ?: return null
        val lambda = scope.parent as? IrSimpleFunction ?: return null
        if (lambda.parameters.size != 2 || lambda.parameters[0] !== scope || lambda.parameters[1] !== owner ||
            scope.type.classFqName != KTableForSelectFqName
        ) return null
        return lambda
    }

    private fun IrCall.parameter(index: Int): IrValueParameter? =
        (arguments[index] as? IrGetValue)?.symbol?.owner as? IrValueParameter

    /**
     * Validate both items before publishing the first field. Keep the original receiver and
     * order of descriptor reads even if the second field cannot be placed in a holder.
     */
    private fun emitColumns(
        file: IrFile,
        call: IrCall,
        lambda: IrSimpleFunction,
        target: IrSimpleFunctionSymbol,
        inputs: Inputs,
        pair: Boolean
    ): IrExpression? {
        val scope = lambda.parameters[0]
        val owner = lambda.parameters[1]
        val first = call.item(inputs, 2) ?: return null
        val second = if (pair) call.item(inputs, 5) ?: return null else null
        val left = emitter.emit(file, call, first) ?: return null
        val right = second?.let { emitter.emit(file, call, it) }
        val builder = DeclarationIrBuilder(context, lambda.symbol, call.startOffset, call.endOffset)
        return builder.irBlock(resultType = call.type) {
            +record(target, scope, owner, call, 2, left)
            // A full or unavailable second holder leaves this argument on the normal path.
            if (pair) +record(target, scope, owner, call, 5, right ?: irNull())
            +irNull(call.type)
        }
    }

    /** A missing label uses the property name, regardless of physical column naming. */
    private fun IrCall.item(inputs: Inputs, index: Int): StaticQueryAst.Projection? {
        if (!inputs.site(index + 2)) return null
        val property = text(index) ?: return null
        val column = inputs.column(property) ?: return null
        val label = text(index + 1)?.ifEmpty { property } ?: return null
        return if (label.isBlank()) null else StaticQueryAst.Projection(column, label)
    }

    /**
     * Only literal names and sites are reused from the original call. New receiver
     * reads prevent sharing IR nodes. Preserve the original site for a late change
     * to a derived source or duplicate output name.
     */
    private fun IrBuilderWithScope.record(
        target: IrSimpleFunctionSymbol,
        scope: IrValueParameter,
        owner: IrValueParameter,
        source: IrCall,
        start: Int,
        candidate: IrExpression
    ) = irCall(target).apply {
        arguments[0] = irGet(scope)
        arguments[1] = irGet(owner)
        arguments[2] = source.arguments[start]
        arguments[3] = source.arguments[start + 1]
        arguments[4] = source.arguments[start + 2]
        arguments[5] = IrConstImpl.long(startOffset, endOffset, context.irBuiltIns.longType, PROJECTION_COLUMN_SHAPE)
        arguments[6] = candidate
    }

    /** An older Core has only the five-argument collector. Leave its FIR recorders intact. */
    private val collector by lazy {
        context.referenceClass(KTableForSelectClassId)?.owner?.functions?.singleOrNull { acceptsColumns(it) }?.symbol
    }

    /** Match the receiver, field owner and SQL item before relying on positional IR arguments. */
    private fun acceptsColumns(function: IrSimpleFunction): Boolean {
        val args = function.parameters
        return function.name == collectorName && function.returnType.isUnit() && args.size == 7 &&
            args[0].kind == IrParameterKind.DispatchReceiver && args[1].type.classFqName == KPojoFqName &&
            (2..4).all { args[it].type.classFqName == StringFqName } &&
            args[5].type.classFqName == StandardClassIds.Long.asSingleFqName() &&
            args[6].type.classFqName == itemType
    }

    private companion object {
        val collectorName = Name.identifier("addCompiledColumn")
        val itemType = FqName("com.kotlinorm.syntax.statement.SqlSelectItem.Expr")
    }
}
