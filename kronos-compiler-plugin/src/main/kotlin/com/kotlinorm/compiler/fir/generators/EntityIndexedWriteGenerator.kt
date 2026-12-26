/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(SymbolInternals::class, DirectDeclarationsAccess::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.resolvers.representsKPojoRelation
import com.kotlinorm.compiler.fir.resolvers.resolvedEntityMapping
import com.kotlinorm.compiler.model.MappingAction
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.KPojoMembers
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.ExhaustivenessStatus
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.builder.buildEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.builder.buildUnitExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenBranch
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenExpression
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol

/**
 * Dispatch by the default SELECT position, accepting a hit only when the logical
 * label matches. A partial or reordered result must behave like a normal set call.
 * Retain one virtual fallback for all misses, including out-of-bounds positions.
 */
internal fun ResolvedEntity.generateIndexedWrite(body: EntityBodyBuilder): FirBlock? {
    val contract = session.symbolProvider.getClassLikeSymbolByClassId(KPojoClassId) as? FirRegularClassSymbol
        ?: return null
    val setter = contract.fir.declarations.filterIsInstance<FirNamedFunction>()
        .singleOrNull { it.name == KPojoMembers.set }?.symbol ?: return null
    val layout = selectedStorage()
    return buildBlock {
        coneTypeOrNull = body.resultType
        if (layout != null && layout.any { it != null }) statements += body.dispatchPosition(layout)
        statements += setter.call(body.resultType, listOf(body.parameter(1), body.parameter(2)), body.receiver())
    }
}

/**
 * Follow the same declaration order, mapping policies and public relation types as
 * __columns. A computed column still consumes a position but has no writable field.
 * The name guard remains necessary even for a direct entity with static annotations.
 */
private fun ResolvedEntity.selectedStorage(): List<FirProperty?>? {
    val writable = writableFields?.toHashSet() ?: return null
    val result = mutableListOf<FirProperty?>()
    for (property in properties ?: return null) {
        val declaration = property.declaration
        val mapping = declaration.resolvedEntityMapping(session) ?: return null
        if (mapping.ignores(MappingAction.SELECT)) continue
        if (!mapping.isColumn(property.publicType.representsKPojoRelation(session))) continue
        result += declaration.takeIf { it in writable && it.delegate == null }
    }
    return result
}

private fun EntityBodyBuilder.dispatchPosition(layout: List<FirProperty?>) = buildWhenExpression {
    usedAsExpression = false
    exhaustivenessStatus = ExhaustivenessStatus.ProperlyExhaustive
    coneTypeOrNull = resultType
    for ((index, property) in layout.withIndex()) {
        if (property == null) continue
        branches += buildWhenBranch(false) {
            condition = matchesParameter(0, intLiteral(index))
            result = buildBlock {
                coneTypeOrNull = resultType
                statements += writeMatchingName(property)
            }
        }
    }
    branches += continueToSetter()
}

/** Reuse the exact same safe cast and raw backing-field write as the name dispatcher. */
private fun EntityBodyBuilder.writeMatchingName(property: FirProperty) = buildWhenExpression {
    usedAsExpression = false
    exhaustivenessStatus = ExhaustivenessStatus.ProperlyExhaustive
    coneTypeOrNull = resultType
    branches += buildWhenBranch(false) {
        condition = matchesParameter(1, stringLiteral(property.name.asString()))
        result = buildBlock {
            coneTypeOrNull = resultType
            statements += assignConvertedValue(property, valueIndex = 2)
            statements += returnStatement(buildUnitExpression {})
        }
    }
    branches += continueToSetter()
}

private fun EntityBodyBuilder.matchesParameter(index: Int, expected: FirExpression) = buildEqualityOperatorCall {
    operation = FirOperation.EQ
    argumentList = intrinsicOperands(parameter(index), expected)
}

private fun EntityBodyBuilder.continueToSetter() = buildWhenBranch(false) {
    condition = buildElseIfTrueCondition {}
    result = buildBlock {
        coneTypeOrNull = resultType
        statements += buildUnitExpression {}
    }
}
