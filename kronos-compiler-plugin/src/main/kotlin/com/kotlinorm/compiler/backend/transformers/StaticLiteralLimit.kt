/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.utils.ConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.JoinedConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.JoinedSelectQueryFqName
import com.kotlinorm.compiler.utils.SelectClauseFqName
import com.kotlinorm.compiler.utils.SelectTakeFunctionName
import com.kotlinorm.compiler.utils.UnionClauseFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal val SelectSkipFunctionName = Name.identifier("skip")
private val bindLimitName = Name.identifier("bindLiteralLimit")
private val limitType = FqName("com.kotlinorm.syntax.limit.SqlLimit")
private val limitOwners = setOf(
    SelectClauseFqName, JoinedSelectQueryFqName, UnionClauseFqName,
    ConstructorSelectClauseClassId.asSingleFqName(), JoinedConstructorSelectClauseClassId.asSingleFqName()
)

/**
 * Lower query.skip(10).take(5) to a single call with a file-local SqlLimit. Run before
 * visiting the receiver so the adjacent call has not already been lowered. Never move
 * a getter, computed count, another kind of modifier or a second skip across a call.
 * Core retains the operation order in case the receiver already has a page.
 */
internal fun StaticQueryAstEmitter.lowerLiteralLimit(
    file: IrFile,
    call: IrCall,
    context: IrPluginContext
): IrCall? {
    val owner = call.symbol.owner.parent as? IrClass ?: return null
    if (owner.modality != Modality.FINAL || owner.fqNameWhenAvailable !in limitOwners) return null
    val amount = call.literalCount(owner, context) ?: return null
    val taking = call.symbol.owner.name == SelectTakeFunctionName
    var receiver = call.arguments[0] ?: return null
    var other: Int? = null
    if (receiver is IrCall && receiver.symbol.owner.name != call.symbol.owner.name) {
        other = receiver.literalCount(owner, context)
        if (other != null) receiver = receiver.arguments[0] ?: return null
    }
    val page = if (taking) StaticQueryAst.Limit(amount, other) else StaticQueryAst.Limit(other, amount)
    // A lone operation uses its own order. In a pair the inner operation executes first.
    val skipFirst = if (other == null) !taking else taking

    // Resolve the member before creating a JVM field. An earlier Core has no such member.
    val target = owner.literalLimitBinder(context) ?: return null
    val literal = emit(file, call, page) ?: return null
    val builder = DeclarationIrBuilder(context, call.symbol, call.startOffset, call.endOffset)
    return builder.irCall(target.symbol).apply {
        type = call.type
        arguments[0] = receiver
        arguments[1] = literal
        arguments[2] = builder.irBoolean(skipFirst)
    }
}

/**
 * Require the final member taking exactly one nonnegative Int literal. In particular a
 * KSelectable extension may construct a derived query, and a negative argument must throw
 * only after all earlier expressions have run. Even a trivial getter stays in the IR.
 */
private fun IrCall.literalCount(owner: IrClass, context: IrPluginContext): Int? {
    val function = symbol.owner
    if (function.name != SelectTakeFunctionName && function.name != SelectSkipFunctionName) return null
    if (function.parent !== owner || function.modality != Modality.FINAL ||
        function.typeParameters.isNotEmpty() || function.returnType.classOrNull != owner.symbol
    ) return null
    val parameters = function.parameters
    if (parameters.size != 2 || parameters[0].kind != IrParameterKind.DispatchReceiver ||
        parameters[1].kind != IrParameterKind.Regular || parameters[1].type != context.irBuiltIns.intType
    ) return null
    return ((arguments[1] as? IrConst)?.value as? Int)?.takeIf { it >= 0 }
}

/** The replacement returns this same final query and accepts only the immutable page and order flag. */
private fun IrClass.literalLimitBinder(context: IrPluginContext) = functions.singleOrNull { member ->
    if (member.name != bindLimitName || member.typeParameters.isNotEmpty() ||
        member.modality != Modality.FINAL || member.returnType.classOrNull != symbol
    ) return@singleOrNull false
    val parameters = member.parameters
    parameters.size == 3 && parameters[0].kind == IrParameterKind.DispatchReceiver &&
        parameters[1].kind == IrParameterKind.Regular && parameters[1].type.classFqName == limitType &&
        parameters[2].kind == IrParameterKind.Regular && parameters[2].type == context.irBuiltIns.booleanType
}
