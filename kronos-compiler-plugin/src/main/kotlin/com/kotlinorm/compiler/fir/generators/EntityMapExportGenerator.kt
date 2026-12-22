/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.entity.KronosEntityKey
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.builder.buildProperty
import org.jetbrains.kotlin.fir.declarations.impl.FirResolvedDeclarationStatusImpl
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.scopes.impl.declaredMemberScope
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirLocalPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.Variance

private val snapshotName = Name.identifier("snapshot")

/**
 * Generate a fresh ordered mutable map on each toDataMap() call. For example,
 * `snapshot.put("id", this.id)` reads the stored id directly, without constructing
 * a Pair and a vararg array or invoking the property's custom getter.
 * The resolver supplies the same ordered, filtered backing fields used for export.
 */
internal fun generateEntityMapExport(
    session: FirSession,
    body: EntityBodyBuilder,
    fields: List<FirProperty>,
): FirBlock? {
    val initializer = session.newSnapshot(body.resultType) ?: return null
    val put = session.mutableMapPut() ?: return null
    val snapshot = session.snapshotVariable(body.resultType, initializer)
    return buildBlock {
        coneTypeOrNull = body.resultType
        statements += snapshot
        // Keep explicit null entries and box primitives at the MutableMap<String, Any?> boundary.
        for (property in fields) {
            statements += put.call(
                session.builtinTypes.nullableAnyType.coneType,
                listOf(stringLiteral(property.name.asString()), body.access(property)),
                receiver = snapshot.readSnapshot(body.resultType)
            )
        }
        statements += body.returnStatement(snapshot.readSnapshot(body.resultType))
    }
}

/** Bind the actual MutableMap member, avoiding same-named extensions in application code. */
private fun FirSession.mutableMapPut(): FirNamedFunctionSymbol? {
    val map = symbolProvider.getClassLikeSymbolByClassId(StandardClassIds.MutableMap) as? FirRegularClassSymbol
        ?: return null
    val scope = declaredMemberScope(map.fir, memberRequiredPhase = FirResolvePhase.STATUS)
    val candidates = mutableListOf<FirNamedFunctionSymbol>()
    scope.processFunctionsByName(KotlinStdlib.mapPut) { if (it.fir.valueParameters.size == 2) candidates += it }
    return candidates.singleOrNull()
}

/**
 * Use the zero-argument standard library overload. Its return type is ordered
 * and mutable on all supported platforms. Supply both type arguments because
 * an empty call has no argument from which FIR2IR could infer either type.
 */
private fun FirSession.newSnapshot(type: ConeKotlinType): FirExpression? {
    val factory = topLevelFunctions(KotlinStdlib.mutableMapOf).singleOrNull {
        it.fir.typeParameters.size == 2 && it.fir.valueParameters.isEmpty()
    } ?: return null
    val types = listOf(builtinTypes.stringType.coneType, builtinTypes.nullableAnyType.coneType)
    return buildFunctionCall {
        coneTypeOrNull = type
        for (argument in types) {
            typeArguments += buildTypeProjectionWithVariance {
                variance = Variance.INVARIANT
                typeRef = buildResolvedTypeRef { coneType = argument }
            }
        }
        argumentList = buildResolvedArgumentList(buildArgumentList {}, linkedMapOf())
        calleeReference = buildResolvedNamedReference {
            name = factory.name
            resolvedSymbol = factory
        }
    }
}

/**
 * Anchor the map in one local so every put and the final return share a single
 * instance. Keep storage local to the method even for singleton entities.
 */
private fun FirSession.snapshotVariable(type: ConeKotlinType, init: FirExpression) = buildProperty {
    resolvePhase = FirResolvePhase.BODY_RESOLVE
    moduleData = this@snapshotVariable.moduleData
    origin = FirDeclarationOrigin.Plugin(KronosEntityKey)
    isLocal = true
    isVar = false
    status = FirResolvedDeclarationStatusImpl(Visibilities.Local, Modality.FINAL, EffectiveVisibility.Local)
    name = snapshotName
    symbol = FirLocalPropertySymbol()
    returnTypeRef = buildResolvedTypeRef { coneType = type }
    initializer = init
}

/** Each use has its own FIR node, bound to the already initialized local. */
private fun FirProperty.readSnapshot(type: ConeKotlinType) = buildPropertyAccessExpression {
    coneTypeOrNull = type
    calleeReference = buildResolvedNamedReference {
        name = this@readSnapshot.name
        resolvedSymbol = this@readSnapshot.symbol
    }
}
