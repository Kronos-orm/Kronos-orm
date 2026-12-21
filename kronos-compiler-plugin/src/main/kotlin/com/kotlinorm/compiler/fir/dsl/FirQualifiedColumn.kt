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

package com.kotlinorm.compiler.fir.dsl

import com.kotlinorm.compiler.fir.resolvers.hasCascadeReferenceFactory
import com.kotlinorm.compiler.fir.resolvers.isStoredInEntityMetadata
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.types.Variance


/**
 * Resolve `Other::field` against the owner in the resolved property reference.
 * A uniquely matching query row supplies the full field directly, including its
 * current table identity. A model outside this query needs a generated provider
 * with field metadata. If that cannot be proven, leave the reference untouched.
 */
internal fun FirRuntimeCalls.qualifiedColumn(
    ref: FirCallableReferenceAccess,
    property: FirPropertySymbol,
    rows: RowBindings? = null
): FirFunctionCall? {
    val refOwner = (ref.resolvedType.typeArguments.firstOrNull() as? ConeKotlinTypeProjection)?.type ?: return null
    val owner = refOwner.fullyExpandedType(session) as? ConeClassLikeType ?: return null
    if (owner.lookupTag.classId != property.callableId?.classId) return null
    if (!property.fir.isStoredInEntityMetadata(session)) return null

    // Read the real source before asking for a provider. Its constructor might require arguments.
    val fieldName = text(property.name.asString())
    rows?.uniqueSourceAccess(ref, owner, property)?.let { row ->
        return emit(ref, CompiledHelper.COLUMN, row, fieldName)
    }

    return providerColumn(ref, owner, fieldName)
}

/**
 * Resolve references outside the joined rows, such as a cascade into a different entity.
 * The qualified helper uses the owner's reified type to obtain its generated factory.
 */
private fun FirRuntimeCalls.providerColumn(
    ref: FirCallableReferenceAccess,
    owner: ConeClassLikeType,
    fieldName: FirExpression
): FirFunctionCall? {
    // Reject entities for which the provider cannot supply a reference instance.
    val model = owner.toClassSymbol(session)?.fir as? FirRegularClass ?: return null
    if (!model.hasCascadeReferenceFactory(session)) return null
    val symbol = resolve(CompiledHelper.QUALIFIED_COLUMN) ?: return null
    val parameter = symbol.fir.valueParameters.singleOrNull() ?: return null
    val result = symbol.fir.returnTypeRef as? FirResolvedTypeRef ?: return null
    val raw = buildArgumentList { arguments += fieldName }
    return buildFunctionCall {
        source = ref.source
        coneTypeOrNull = result.coneType
        typeArguments += buildTypeProjectionWithVariance {
            variance = Variance.INVARIANT
            typeRef = buildResolvedTypeRef { coneType = owner }
        }
        argumentList = buildResolvedArgumentList(raw, linkedMapOf(fieldName to parameter))
        calleeReference = buildResolvedNamedReference {
            source = ref.source
            name = symbol.name
            resolvedSymbol = symbol
        }
    }
}
