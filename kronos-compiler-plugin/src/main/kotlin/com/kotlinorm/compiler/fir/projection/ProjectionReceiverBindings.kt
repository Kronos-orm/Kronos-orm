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

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class, FirExtensionApiInternals::class)

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.utils.ProjectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.joinRows
import com.kotlinorm.compiler.fir.utils.resolvedProjectionAccessType
import com.kotlinorm.compiler.fir.utils.selectedTypeArgumentOrNull
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.calls.candidate.CallInfo
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.Name



/** Recovers unresolved simple receivers from the current select and, for JOINs, its nearest JOIN scope. */
internal fun projectionReceiverBindings(
    projectionLambda: FirAnonymousFunction,
    sourceType: ConeKotlinType,
    sourceValues: ProjectionSourceValueAccessors,
    joinLambda: FirAnonymousFunction?,
): ProjectionReceiverBindings {
    val bindings = mutableListOf<ProjectionReceiverBinding>()
    val projectionScope = projectionLambda.body?.source ?: projectionLambda.source
    sourceValues.names.forEach { name ->
        val parameter = projectionLambda.valueParameters.firstOrNull { it.name == name }
        bindings += ProjectionReceiverBinding(
            name = name,
            symbol = parameter?.symbol,
            type = sourceType,
            scope = projectionScope,
            lexicalPriority = 0,
            nullExtended = projectionLambda.joinRows?.optional?.contains(0) == true,
        )
    }

    // Local projection parameters take precedence over captured JOIN rows with the same name.
    joinLambda ?: return ProjectionReceiverBindings(bindings)
    val joinReceiverType = joinLambda.joinSourceReceiverType() ?: return ProjectionReceiverBindings(bindings)
    val joinScope = joinLambda.body?.source ?: joinLambda.source
    val parameterTypes = joinReceiverType.typeArguments.map { argument ->
        (argument as? ConeKotlinTypeProjection)?.type
    }
    joinLambda.valueParameters.forEachIndexed { index, parameter ->
        val type = (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType
            ?: parameterTypes.getOrNull(index)
            ?: return@forEachIndexed
        bindings += ProjectionReceiverBinding(
            name = parameter.name,
            symbol = parameter.symbol,
            type = type,
            scope = joinScope,
            lexicalPriority = 1,
            nullExtended = projectionLambda.joinRows?.optional?.contains(index) == true,
        )
    }
    return ProjectionReceiverBindings(bindings)
}

/**
 * Uses the KPojo receiver as Source for normal selects, and the receiver's Selected
 * type as Source when selecting from a selectable query layer.
 */
internal fun CallInfo.selectSourceType(
    projectionLambda: FirAnonymousFunction,
    joinLambda: FirAnonymousFunction?,
): ConeKotlinType? {
    val receiverResolvedType = (explicitReceiver as? FirPropertyAccessExpression)
        ?.resolvedProjectionAccessType()
    val projectionParameterType = projectionLambda.valueParameters
        .singleOrNull()
        ?.let { parameter -> (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType }
    val joinSourceType = joinLambda
        ?.joinSourceReceiverType()
        ?.selectedTypeArgumentOrNull(selectFromIndex = 0)
    return sequenceOf(
        explicitReceiver?.coneTypeOrNull,
        receiverResolvedType,
        projectionParameterType,
        joinSourceType,
    ).firstNotNullOfOrNull { candidate -> candidate?.sourceRowTypeOrNull() }
}

private fun ConeKotlinType.sourceRowTypeOrNull(): ConeKotlinType? {
    var current = this
    while (true) {
        val classType = current as? ConeClassLikeType ?: return null
        val selectedType = classType.selectedTypeArgumentOrNull(selectFromIndex = 0) ?: return classType
        if (selectedType == current) return null
        current = selectedType
    }
}

internal data class ProjectionReceiverBinding(
    val name: Name,
    val symbol: FirValueParameterSymbol?,
    val type: ConeKotlinType,
    val scope: KtSourceElement?,
    val lexicalPriority: Int,
    val nullExtended: Boolean = false,
) {
    val scopeSize: Int
        get() = scope?.let { it.endOffset - it.startOffset } ?: Int.MAX_VALUE

    fun contains(source: KtSourceElement?): Boolean =
        source == null || scope == null ||
            (scope.startOffset <= source.startOffset && source.endOffset <= scope.endOffset)

    fun matches(access: FirPropertyAccessExpression): Boolean {
        val accessSymbol = (access.calleeReference as? FirResolvedNamedReference)?.resolvedSymbol
        return when (accessSymbol) {
            is FirValueParameterSymbol -> symbol == accessSymbol
            null -> name == access.calleeReference.name
            else -> false
        }
    }
}

internal class ProjectionReceiverBindings(
    private val bindings: List<ProjectionReceiverBinding>,
) {
    fun typeOf(access: FirPropertyAccessExpression): ConeKotlinType? = bindingOf(access)?.type

    fun bindingOf(access: FirPropertyAccessExpression): ProjectionReceiverBinding? = bindings
        .asSequence()
        .filter { binding -> binding.matches(access) && binding.contains(access.source) }
        .minWithOrNull(compareBy<ProjectionReceiverBinding> { it.scopeSize }.thenBy { it.lexicalPriority })
}
