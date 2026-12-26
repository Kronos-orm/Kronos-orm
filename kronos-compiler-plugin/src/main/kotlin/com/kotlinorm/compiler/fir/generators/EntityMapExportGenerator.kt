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
import com.kotlinorm.compiler.utils.AppendGeneratedEntityFieldId
import com.kotlinorm.compiler.utils.GeneratedEntityMapId
import com.kotlinorm.compiler.utils.GeneratedEntitySnapshotId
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
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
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
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

private val snapshotName = Name.identifier("snapshot")

/**
 * Generate a fresh ordered mutable map on each toDataMap() call. For example,
 * `appendGeneratedEntityField(snapshot, "id", this.id)` reads the physical id directly.
 * The local map cannot escape before the return. Only stored fields participate, so
 * no property getter can observe the partially populated snapshot.
 */
internal fun generateEntityMapExport(
    session: FirSession,
    body: EntityBodyBuilder,
    fields: List<FirProperty>,
): FirBlock? {
    val distinct = fields.size in 2..32 && fields.haveUniqueNames()
    // Only the JVM runtime supplies the packed factory. Small maps retain spare capacity.
    if (distinct && fields.size > 4) {
        session.packedSnapshot(body, fields)?.let { return it }
    }

    return session.localSnapshot(body, fields, distinct)
}

/**
 * Use the append helper only for distinct names. Older runtimes and duplicate
 * names both retain MutableMap.put, including its last-write-wins behavior.
 */
private fun FirSession.localSnapshot(
    body: EntityBodyBuilder,
    fields: List<FirProperty>,
    distinct: Boolean
): FirBlock? {
    val initializer = newSnapshot(body.resultType, fields.size) ?: return null
    val append = if (distinct) snapshotAppender() else null
    val writer = append ?: mutableMapPut() ?: return null
    val snapshot = snapshotVariable(body.resultType, initializer)
    return buildBlock {
        coneTypeOrNull = body.resultType
        statements += snapshot
        // Keep explicit null entries and box primitives at the MutableMap<String, Any?> boundary.
        for (property in fields) {
            val map = snapshot.readSnapshot(body.resultType)
            val name = stringLiteral(property.name.asString())
            val value = body.access(property)
            statements += if (append != null) {
                append.call(builtinTypes.unitType.coneType, listOf(map, name, value))
            } else {
                writer.call(builtinTypes.nullableAnyType.coneType, listOf(name, value), receiver = map)
            }
        }
        statements += body.returnStatement(snapshot.readSnapshot(body.resultType))
    }
}

/** Require the non-generic map, name and value overload supplied by Core. */
private fun FirSession.snapshotAppender(): FirNamedFunctionSymbol? =
    topLevelFunctions(AppendGeneratedEntityFieldId).singleOrNull {
        it.fir.valueParameters.size == 3 && it.fir.typeParameters.isEmpty()
    }

/** After ignore rules, a duplicate still requires put's last-value, first-position semantics. */
private fun List<FirProperty>.haveUniqueNames(): Boolean {
    val names = hashSetOf<String>()
    return all { names.add(it.name.asString()) }
}

/**
 * For example, generate generatedEntitySnapshot("id", this.id, "name", this.name, ...).
 * FIR2IR allocates one final array and fills it in source order. Every value is a
 * single argument, including arrays and nulls. A failed read never publishes the map.
 */
private fun FirSession.packedSnapshot(body: EntityBodyBuilder, fields: List<FirProperty>): FirBlock? {
    val factory = topLevelFunctions(GeneratedEntitySnapshotId).singleOrNull {
        it.fir.typeParameters.isEmpty() && it.fir.valueParameters.singleOrNull()?.isVararg == true
    } ?: return null
    val slots = ArrayList<FirExpression>(fields.size * 2)
    for (property in fields) {
        slots += stringLiteral(property.name.asString())
        slots += body.access(property)
    }
    // Any? forces Object[] even when all properties happen to be strings.
    val arguments = metadataVararg(builtinTypes.nullableAnyType.coneType, slots)
    return buildBlock {
        coneTypeOrNull = body.resultType
        statements += body.returnStatement(factory.call(body.resultType, listOf(arguments)))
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
 * Size the map from the fields actually exported, including nullable properties
 * but excluding ignored storage. At the default JVM load factor of 3/4, a map
 * holding 17 entries needs at least 23 buckets before rounding to a power of two.
 * Compute the hint here so the generated method contains only an integer literal.
 */
private fun FirSession.newSnapshot(type: ConeKotlinType, fieldCount: Int): FirExpression? {
    val factory = topLevelFunctions(GeneratedEntityMapId).singleOrNull {
        it.fir.valueParameters.size == 1 && it.fir.typeParameters.isEmpty()
    } ?: return null
    // Round up without oversizing exact thresholds such as 12 entries in 16 buckets.
    val capacity = ((fieldCount * 4L + 2) / 3).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return factory.call(type, listOf(intLiteral(capacity)))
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
