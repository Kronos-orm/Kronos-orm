/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.generators.call
import com.kotlinorm.compiler.fir.generators.intLiteral
import com.kotlinorm.compiler.fir.utils.argumentValue
import com.kotlinorm.compiler.fir.utils.isBottomOrErrorType
import com.kotlinorm.compiler.fir.utils.rowBindings
import com.kotlinorm.compiler.fir.utils.withoutCasts
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.fir.FirFunctionTarget
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.declarations.InlineStatus
import org.jetbrains.kotlin.fir.declarations.builder.buildAnonymousFunctionCopy
import org.jetbrains.kotlin.fir.declarations.builder.buildValueParameterCopy
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirNamedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCallCopy
import org.jetbrains.kotlin.fir.expressions.builder.buildNamedArgumentExpressionCopy
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.typeContext
import org.jetbrains.kotlin.fir.types.withNullability
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Generate a separate row mapper for the selected constructor.
 *
 * For `Summary(name = it.name, id = it.id)`, column 1 supplies name and column 2
 * supplies id, even if the constructor declares id first. Kotlin still owns overload
 * selection, argument reordering and evaluation of any omitted default parameters.
 */
internal class ConstructorRowMapper(
    private val runtime: FirRuntimeCalls,
    private val selector: FirAnonymousFunction,
    private val reader: FirNamedFunctionSymbol
) {
    private val session = runtime.session
    private val owner = FirAnonymousFunctionSymbol()
    private val rowType = buildResolvedTypeRef {
        coneType = reader.valueParameterSymbols.first().resolvedReturnType
    }
    private val row = buildValueParameterCopy(selector.valueParameters.single()) {
        val parameter = FirValueParameterSymbol()
        symbol = parameter
        // The implicit it shares the lambda's offsets. Give the generated row its own source identity.
        source = selector.valueParameters.single().source?.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(parameter))
        containingDeclarationSymbol = owner
        returnTypeRef = rowType
    }

    /**
     * The mapper has a fresh parameter, return target and function type. Drop the
     * selector's extension receiver and control-flow graph so no SQL scope or source
     * row survives into the mapper that the query stores for later execution.
     */
    fun build(constructor: FirFunctionCall, resultType: ConeKotlinType): FirAnonymousFunctionExpression? {
        val invocation = readConstructor(constructor) ?: return null
        val returnTarget = FirFunctionTarget(null, true)
        val mapperType = KotlinStdlib.unaryFunction.constructClassLikeType(arrayOf(rowType.coneType, resultType), false)
        val mapper = buildAnonymousFunctionCopy(selector) {
            // Only the selector is user-written. Keep the mapper anchored for debugging
            // without claiming the same real source declaration twice in FIR.
            source = selector.source?.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(owner))
            symbol = owner
            receiverParameter = null
            inlineStatus = InlineStatus.NoInline
            invocationKind = null
            controlFlowGraphReference = null
            valueParameters.clear()
            valueParameters += row
            returnTypeRef = buildResolvedTypeRef { coneType = resultType }
            typeRef = buildResolvedTypeRef { coneType = mapperType }
            body = buildBlock {
                source = constructor.source
                coneTypeOrNull = resultType
                statements += buildReturnExpression {
                    source = constructor.source
                    target = returnTarget
                    result = invocation
                }
            }
        }
        returnTarget.bind(mapper)
        return buildAnonymousFunctionExpression {
            source = mapper.source
            anonymousFunction = mapper
            isTrailingLambda = true
        }
    }

    /**
     * Keep the constructor's resolved parameter mapping. Read only explicitly supplied
     * operands, in encounter order. Named wrappers must point at the replacement read
     * so FIR2IR does not evaluate the original source property a second time.
     */
    private fun readConstructor(constructor: FirFunctionCall): FirFunctionCall? {
        val resolved = constructor.argumentList as? FirResolvedArgumentList ?: return null
        val bound = linkedMapOf<FirExpression, FirValueParameter>()
        val rows = selector.rowBindings(isUpdate = false)
        for ((argument, parameter) in resolved.mapping) {
            val operand = argument.argumentValue()
            val type = operand.coneTypeOrNull ?: return null
            // Nothing? itself cannot be reified. A typed nullable parameter can accept SQL NULL.
            val target = when {
                type.isBottomOrErrorType() -> (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return null
                // Outer JOINs can produce SQL NULL even for a non-null Kotlin property.
                rows.nullExtended(operand.withoutCasts()) -> type.withNullability(true, session.typeContext)
                else -> type
            }
            val value = readValue(operand, target, bound.size + 1)
            val replacement = if (argument is FirNamedArgumentExpression) {
                buildNamedArgumentExpressionCopy(argument) { expression = value }
            } else value
            bound[replacement] = parameter
        }
        val raw = buildArgumentList { arguments.addAll(bound.keys) }
        return buildFunctionCallCopy(constructor) { argumentList = buildResolvedArgumentList(raw, bound) }
    }

    /**
     * Bind a one-based result position to the argument's exact logical type. Row.get
     * will use the task's column metadata for storage and codec selection, including
     * when a constructor accepts a wider supertype than the selected expression.
     */
    private fun readValue(origin: FirExpression, type: ConeKotlinType, position: Int): FirFunctionCall {
        val access = buildPropertyAccessExpression {
            source = origin.source
            coneTypeOrNull = rowType.coneType
            calleeReference = buildResolvedNamedReference {
                // FIR2IR takes GET_VAR's start from the reference and its end from the access.
                source = origin.source
                name = row.name
                resolvedSymbol = row.symbol
            }
        }
        val arguments = listOf(access, intLiteral(position))
        return scalarReader(type)?.call(type, arguments) ?: reader.call(type, arguments, typeArgument = type)
    }

    /**
     * For `Card(it.id, it.name)`, resolve the concrete readers once at compilation.
     * Choose after outer-join null extension and alias expansion. A value class
     * over Int, a platform type or a generic argument needs the full reified read.
     * A separately installed plugin may also see Core without the new helpers.
     */
    private fun scalarReader(type: ConeKotlinType): FirNamedFunctionSymbol? {
        val scalar = type.fullyExpandedType(session) as? ConeClassLikeType ?: return null
        val helper = scalar.readerHelper() ?: return null
        val symbol = runtime.resolve(helper) ?: return null
        return symbol.takeIf { it.matchesReader(scalar) }
    }

    /** Null extension has already run, so choose the reader for the final SQL result type. */
    private fun ConeClassLikeType.readerHelper(): CompiledHelper? = when (lookupTag.classId) {
        StandardClassIds.Int ->
            if (isMarkedNullable) CompiledHelper.CONSTRUCTOR_NULLABLE_INT else CompiledHelper.CONSTRUCTOR_INT
        StandardClassIds.Long ->
            if (isMarkedNullable) CompiledHelper.CONSTRUCTOR_NULLABLE_LONG else CompiledHelper.CONSTRUCTOR_LONG
        StandardClassIds.String ->
            if (isMarkedNullable) CompiledHelper.CONSTRUCTOR_NULLABLE_STRING else CompiledHelper.CONSTRUCTOR_STRING
        else -> null
    }

    /** Reject incompatible helpers before emitting a non-reified read into the user's mapper. */
    private fun FirNamedFunctionSymbol.matchesReader(scalar: ConeClassLikeType): Boolean {
        val parameters = valueParameterSymbols
        return typeParameterSymbols.isEmpty() && resolvedReturnType == scalar && parameters.size == 2 &&
            parameters[0].resolvedReturnType == rowType.coneType &&
            parameters[1].resolvedReturnType == reader.valueParameterSymbols[1].resolvedReturnType
    }
}
