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

import com.kotlinorm.compiler.fir.ide.projectionCallbackText
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.text
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVarargArgumentsExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.types.ConstantValueKind

/** Build resolved calls in the current session. No source offsets or cross-session symbols. */
internal class FirRuntimeCalls(val session: FirSession) {
    fun text(value: String) = buildLiteralExpression(null, ConstantValueKind.String, value, setType = true)

    /** Create a resolved Long constant used by compact SQL shape-cache keys. */
    fun long(value: Long) = buildLiteralExpression(null, ConstantValueKind.Long, value, setType = true)

    fun function(
        origin: FirExpression,
        name: String,
        values: List<FirExpression>,
        site: FirExpression? = null
    ): FirFunctionCall? {
        if (site != null) {
            val operands = varargs(CompiledHelper.CACHED_FUNCTION, values) ?: return null
            return emit(origin, CompiledHelper.CACHED_FUNCTION, site, text(name), operands)
        }
        val operands = varargs(CompiledHelper.FUNCTION, values) ?: return null
        return emit(origin, CompiledHelper.FUNCTION, text(name), operands)
    }

    fun resolve(helper: CompiledHelper) = resolve(helper.fqName)

    private fun resolve(id: FqName) =
        session.symbolProvider.getTopLevelFunctionSymbols(id.parent(), id.shortName()).singleOrNull()

    /**
     * Construct the recorded argument list from the helper's declared vararg element type.
     * A failure to resolve that type prevents the callback from being partially lowered.
     */
    fun varargs(helper: CompiledHelper, values: List<FirExpression>): FirExpression? {
        val symbol = resolve(helper) ?: return null
        val parameter = symbol.fir.valueParameters.lastOrNull()?.takeIf { it.isVararg } ?: return null
        val type = (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return null
        val element = (type.typeArguments.singleOrNull() as? ConeKotlinTypeProjection)?.type ?: return null
        return buildVarargArgumentsExpression {
            coneTypeOrNull = type
            coneElementTypeOrNull = element
            arguments.addAll(values)
        }
    }

    fun emit(origin: FirExpression, helper: CompiledHelper, vararg args: FirExpression): FirFunctionCall? =
        invoke(origin, helper.fqName, *args)

    /**
     * Bind a helper call to its resolved declaration and map each generated value to its parameter.
     * Keep the originating expression's source range for FIR2IR. The assignment recorder alone
     * infers a type argument from the value because its result feeds the original Kotlin setter.
     */
    fun invoke(origin: FirExpression, id: FqName, vararg args: FirExpression): FirFunctionCall? {
        val symbol = resolve(id) ?: return null
        val parameters = symbol.fir.valueParameters
        if (!parameters.acceptArguments(args.size)) return null
        val result = symbol.fir.returnTypeRef as? FirResolvedTypeRef ?: return null
        val raw = buildArgumentList { arguments.addAll(args) }
        return buildFunctionCall {
            source = origin.source
            if (symbol.fir.typeParameters.isEmpty()) {
                coneTypeOrNull = result.coneType
            } else {
                val valueType = assignmentValueType(id, symbol.fir.typeParameters.size, args) ?: return null
                coneTypeOrNull = valueType
                typeArguments += buildTypeProjectionWithVariance {
                    variance = Variance.INVARIANT
                    typeRef = buildResolvedTypeRef { coneType = valueType }
                }
            }
            argumentList = buildResolvedArgumentList(raw, args.zip(parameters).toMap(linkedMapOf()))
            calleeReference = buildResolvedNamedReference {
                // FIR2IR takes the start from the callee and the end from the whole call.
                source = origin.source
                name = symbol.name
                resolvedSymbol = symbol
            }
        }
    }

    /** Every omitted trailing parameter needs a default. Check in place without allocating a sublist. */
    private fun List<FirValueParameter>.acceptArguments(count: Int): Boolean {
        if (count > size) return false
        for (index in count until size) {
            if (this[index].defaultValue == null) return false
        }
        return true
    }

    /**
     * Only assignment recorders pass their RHS back to a Kotlin setter. The slot recorder
     * has trailing type metadata, so the final argument is not its assigned value.
     */
    private fun assignmentValueType(id: FqName, arity: Int, args: Array<out FirExpression>): ConeKotlinType? {
        if (arity != 1) return null
        return when (id) {
            CompiledHelper.ASSIGNMENT.fqName -> args.last().resolvedType
            CompiledHelper.SET_SLOT.fqName -> args[3].resolvedType
            else -> null
        }
    }
}

/**
 * Fingerprint the expression and its range in both the CLI light tree and the IDE PSI.
 * Equal fragments at the same offsets in different files may share a cache bucket.
 * Runtime shape equality and scope-local slot identity still decide safe reuse.
 */
internal fun FirExpression.compiledCallSiteId(prefix: String = "fir"): String? {
    val source = source ?: return null
    if (source.startOffset < 0 || source.endOffset < source.startOffset) return null
    val identity = if (source is KtPsiSourceElement) source.projectionCallbackText() else source.text
    if (identity == null) return null
    var hash = -0x340d631b7bdddcdbL
    for (character in identity) hash = (hash xor character.code.toLong()) * 0x100000001b3L
    return "${prefix}_${hash.toULong().toString(16)}_${source.startOffset}_${source.endOffset}"
}
