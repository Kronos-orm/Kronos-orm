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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.ide.hasProjectionNavigationHost
import com.kotlinorm.compiler.utils.JoinSelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.JoinSourceClassId
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.ProjectionFunctionNames
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionCallableId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.types.Variance


/**
 * Bind the Core projection helper to the source, selected row and context inferred by FIR.
 * Keep the receiver of the selected overload so reselecting a query cannot switch to the
 * entity extension. The backend only replaces references to the two generated class symbols.
 */
internal fun FirSession.generatedProjectionCall(
    call: FirFunctionCall,
    original: FirNamedFunctionSymbol,
    refined: FirNamedFunctionSymbol
): FirFunctionCall? {
    // IDE navigation should still lead to the public select/map declaration.
    if (original.name !in ProjectionFunctionNames || hasProjectionNavigationHost(call.source)) return null
    val result = (refined.fir.returnTypeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return null
    val types = projectionArguments(result) ?: return null

    fun FirNamedFunctionSymbol.receiverId() =
        ((fir.receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType)?.lookupTag?.classId

    val join = result.lookupTag.classId == JoinedSelectQueryClassId
    val id = if (join) JoinSelectGeneratedProjectionCallableId else SelectGeneratedProjectionCallableId
    val receiverId = if (join) JoinSourceClassId else original.receiverId()
    val target = symbolProvider.getTopLevelFunctionSymbols(id.packageName, id.callableName).singleOrNull {
        it.fir.typeParameters.size == ProjectionSymbols.typeCount && it.fir.valueParameters.size == 1 && it.receiverId() == receiverId
    } ?: return null
    val receiver = call.extensionReceiver ?: call.dispatchReceiver ?: return null
    val lambda = call.argumentList.arguments.singleOrNull() ?: return null
    val raw = buildArgumentList { arguments.add(lambda) }
    return buildFunctionCall {
        source = call.source
        coneTypeOrNull = result
        explicitReceiver = call.explicitReceiver
        extensionReceiver = receiver
        types.forEach { type ->
            typeArguments += buildTypeProjectionWithVariance {
                variance = Variance.INVARIANT
                typeRef = buildResolvedTypeRef { coneType = type }
            }
        }
        argumentList = buildResolvedArgumentList(raw, linkedMapOf(lambda to target.fir.valueParameters.single()))
        calleeReference = buildResolvedNamedReference {
            source = call.calleeReference.source
            name = target.name
            resolvedSymbol = target
        }
    }
}

/**
 * Only reify the generated result and context of this session. Unrefined identity
 * selectors also have three type arguments, but they keep the original Core entry point.
 */
private fun FirSession.projectionArguments(result: ConeClassLikeType): List<ConeKotlinType>? {
    if (result.typeArguments.size != ProjectionSymbols.typeCount) return null
    val types = result.typeArguments.map { (it as? ConeKotlinTypeProjection)?.type ?: return null }
    val selected = types[ProjectionSymbols.resultIndex] as? ConeClassLikeType ?: return null
    val context = types[ProjectionSymbols.contextIndex] as? ConeClassLikeType ?: return null
    val selectedId = selected.lookupTag.classId
    val contextId = context.lookupTag.classId
    if (KronosProjectionRegistry.find(this, selectedId)?.classId != selectedId ||
        KronosProjectionRegistry.find(this, contextId)?.contextClassId != contextId
    ) return null
    return types
}
