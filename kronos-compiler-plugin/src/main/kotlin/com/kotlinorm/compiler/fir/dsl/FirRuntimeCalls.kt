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
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.*
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.ConstantValueKind

/** Build resolved calls in the current session. No source offsets or cross-session symbols. */
internal class FirRuntimeCalls(val session: FirSession) {
    fun text(value: String) = buildLiteralExpression(null, ConstantValueKind.String, value, setType = true)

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
            coneTypeOrNull = result.coneType
            argumentList = buildResolvedArgumentList(raw, args.zip(parameters).toMap(linkedMapOf()))
            calleeReference = buildResolvedNamedReference {
                name = symbol.name
                resolvedSymbol = symbol
            }
        }
    }
}
