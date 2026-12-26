/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.ide.hasProjectionNavigationHost
import com.kotlinorm.compiler.fir.transformers.FirSqlTransformer
import com.kotlinorm.compiler.fir.utils.argumentValue
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.isBottomOrErrorType
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.ConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.JoinedConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.JoinSelectConstructorProjectionCallableId
import com.kotlinorm.compiler.utils.JoinSourceClassId
import com.kotlinorm.compiler.utils.SelectConstructorProjectionCallableId
import com.kotlinorm.compiler.utils.SelectExtensionId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCallCopy
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.types.Variance

/** Resolved constructor information shared by navigation and executable lowering. */
private class ConstructorProjectionCall(
    val fields: FirAnonymousFunctionExpression,
    val constructor: FirFunctionCall,
    val arguments: FirResolvedArgumentList,
    val sourceType: ConeKotlinType,
    val resultType: ConeKotlinType
)

/**
 * Type `User().select { Summary(it.id, it.name) }` as ConstructorSelectClause<User, Summary>.
 * Wait for completed overload resolution so imported, local and overloaded constructors use
 * Kotlin's actual symbol. Keep existing entity and explicit typed projections on their own path.
 */
internal fun FirSession.constructorProjectionCall(
    call: FirFunctionCall,
    original: FirNamedFunctionSymbol,
    transformer: FirSqlTransformer
): FirFunctionCall? {
    if (!original.callableId.isProjectionEntryPoint()) return null
    // JOIN selects its root from the dispatch receiver. The entity extension declares T itself.
    val join = original.callableId != SelectExtensionId
    val expectedParameters = if (join) 0 else 1
    if (original.typeParameterSymbols.size != expectedParameters) return null
    val projection = resolveConstructorProjection(call) ?: return null
    val clause = if (join) JoinedConstructorSelectClauseClassId else ConstructorSelectClauseClassId
    val query = clause.constructClassLikeType(arrayOf(projection.sourceType, projection.resultType), false)

    // Keep the original reference for navigation. Compilation additionally needs a real Core callee.
    if (hasProjectionNavigationHost(call.source)) return buildFunctionCallCopy(call) { coneTypeOrNull = query }
    return lowerConstructorProjection(call, original, transformer, projection, join, query)
}

/**
 * Resolve the helper and build the mapper before rewriting the selector. Failure to resolve
 * any symbol must leave the original callback untouched. Preserve the source and callee
 * ranges independently for diagnostics on the rewritten expression.
 */
private fun FirSession.lowerConstructorProjection(
    call: FirFunctionCall,
    original: FirNamedFunctionSymbol,
    transformer: FirSqlTransformer,
    projection: ConstructorProjectionCall,
    join: Boolean,
    query: ConeClassLikeType
): FirFunctionCall? {
    val fields = projection.fields
    val lambda = fields.anonymousFunction
    val constructor = projection.constructor
    val sourceType = projection.sourceType
    val resultType = projection.resultType
    val helper = constructorProjectionHelper(original, join) ?: return null
    val runtime = FirRuntimeCalls(this)
    val reader = runtime.resolve(CompiledHelper.CONSTRUCTOR_VALUE) ?: return null
    if (reader.valueParameterSymbols.size != 2 || reader.typeParameterSymbols.size != 1) return null
    val mapper = ConstructorRowMapper(runtime, lambda, reader).build(constructor, resultType) ?: return null
    val receiver = (if (join) call.dispatchReceiver else call.extensionReceiver) ?: return null
    val arguments = projection.arguments.mapping.keys.map { it.argumentValue() }
    if (!transformer.rewriteConstructor(lambda, constructor, arguments)) return null

    // Each argument contributes one SQL expression and one read at the same ordinal.
    val raw = buildArgumentList { this.arguments.addAll(listOf(fields, mapper)) }
    val parameters = helper.fir.valueParameters
    return buildFunctionCall {
        source = call.source
        coneTypeOrNull = query
        explicitReceiver = call.explicitReceiver
        extensionReceiver = receiver
        typeArguments += sourceType.constructorTypeArgument()
        typeArguments += resultType.constructorTypeArgument()
        argumentList = buildResolvedArgumentList(raw, linkedMapOf(fields to parameters[0], mapper to parameters[1]))
        calleeReference = buildResolvedNamedReference {
            source = call.calleeReference.source
            name = helper.name
            resolvedSymbol = helper
        }
    }
}

/**
 * Resolve the original lambda without mutating it. Only an ordinary constructor with
 * resolved, non-vararg arguments can map its SQL columns to row positions. The original
 * argument mapping remains authoritative for named arguments and omitted defaults.
 */
private fun FirSession.resolveConstructorProjection(call: FirFunctionCall): ConstructorProjectionCall? {
    val fields = call.argumentList.arguments.singleOrNull()?.argumentValue() as? FirAnonymousFunctionExpression ?: return null
    val lambda = fields.anonymousFunction
    val constructor = lambda.dslBody?.lastExpression() as? FirFunctionCall ?: return null
    val arguments = constructor.projectionArguments() ?: return null
    val sourceType = (lambda.valueParameters.singleOrNull()?.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return null
    val resultType = projectionDtoType(constructor) ?: return null
    return ConstructorProjectionCall(fields, constructor, arguments, sourceType, resultType)
}

/** Leave unresolved calls and existing KPojo projections to their normal Kotlin and Kronos paths. */
private fun FirSession.projectionDtoType(constructor: FirFunctionCall): ConeKotlinType? {
    val type = constructor.coneTypeOrNull ?: return null
    return type.takeUnless { it.isBottomOrErrorType() || it.isKPojoLikeType(this) }
}

/**
 * A constructor whose invocation requires an outer receiver or context cannot be moved
 * into the generated row mapper. Each remaining argument must have exactly one position.
 */
private fun FirFunctionCall.projectionArguments(): FirResolvedArgumentList? {
    if (callable() !is FirConstructorSymbol || dispatchReceiver != null || contextArguments.isNotEmpty()) return null
    val arguments = argumentList as? FirResolvedArgumentList ?: return null
    val mapping = arguments.mapping
    return arguments.takeIf { mapping.isNotEmpty() && mapping.values.none { it.isVararg } }
}

/**
 * Match the original extension receiver for regular queries. JOIN members instead
 * expose a concrete JoinSourceN, which shares the generic JoinSource helper.
 */
private fun FirSession.constructorProjectionHelper(original: FirNamedFunctionSymbol, join: Boolean): FirNamedFunctionSymbol? {
    val id = if (join) JoinSelectConstructorProjectionCallableId else SelectConstructorProjectionCallableId
    val receiver = if (join) JoinSourceClassId else original.projectionReceiverId()
    return symbolProvider.getTopLevelFunctionSymbols(id.packageName, id.callableName).singleOrNull {
        it.typeParameterSymbols.size == 2 && it.fir.valueParameters.size == 2 && it.projectionReceiverId() == receiver
    }
}

/** Preserve all generic arguments and nullability for both DTO and decoded scalar types. */
internal fun ConeKotlinType.constructorTypeArgument() = buildTypeProjectionWithVariance {
    variance = Variance.INVARIANT
    typeRef = buildResolvedTypeRef { coneType = this@constructorTypeArgument }
}
