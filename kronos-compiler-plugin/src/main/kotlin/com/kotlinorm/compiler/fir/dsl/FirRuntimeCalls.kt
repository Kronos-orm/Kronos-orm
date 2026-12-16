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

import org.jetbrains.kotlin.fir.FirSession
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
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.types.ConstantValueKind

/** Build resolved calls in the current session. No source offsets or cross-session symbols. */
internal class FirRuntimeCalls(val session: FirSession) {
    fun text(value: String) = buildLiteralExpression(null, ConstantValueKind.String, value, setType = true)

    fun function(origin: FirExpression, name: String, values: List<FirExpression>): FirFunctionCall? {
        val symbol = session.symbolProvider.getTopLevelFunctionSymbols(
            FqName("com.kotlinorm.functions"), Name.identifier("compiledFunction")
        ).singleOrNull() ?: return null
        val parameter = symbol.fir.valueParameters.lastOrNull()?.takeIf { it.isVararg } ?: return null
        val arrayType = parameter.returnTypeRef as? FirResolvedTypeRef ?: return null
        val operands = buildVarargArgumentsExpression {
            coneTypeOrNull = arrayType.coneType
            coneElementTypeOrNull = session.builtinTypes.nullableAnyType.coneType
            arguments.addAll(values)
        }
        return emit(origin, "compiledFunction", text(name), operands)
    }

    fun emit(origin: FirExpression, name: String, vararg args: FirExpression): FirFunctionCall? =
        invoke(origin, FqName("com.kotlinorm.functions.$name"), *args)

    fun invoke(origin: FirExpression, id: FqName, vararg args: FirExpression): FirFunctionCall? {
        val symbol = session.symbolProvider.getTopLevelFunctionSymbols(id.parent(), id.shortName()).singleOrNull()
            ?: return null
        val parameters = symbol.fir.valueParameters
        if (parameters.size < args.size || parameters.drop(args.size).any { it.defaultValue == null }) return null
        val result = symbol.fir.returnTypeRef as? FirResolvedTypeRef ?: return null
        val raw = buildArgumentList { arguments.addAll(args) }
        return buildFunctionCall {
            source = origin.source
            if (symbol.fir.typeParameters.isEmpty()) {
                coneTypeOrNull = result.coneType
            } else {
                // compiledAssignment<T> records the value while preserving the original setter's type.
                if (id.shortName().asString() != "compiledAssignment" || symbol.fir.typeParameters.size != 1) return null
                val valueType = args.last().resolvedType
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
}
