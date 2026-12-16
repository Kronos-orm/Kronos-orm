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

import com.kotlinorm.compiler.fir.lastExpression
import com.kotlinorm.compiler.fir.projectionItems
import com.kotlinorm.compiler.fir.projectionStatementOrNull
import com.kotlinorm.compiler.fir.stringLiteralValue
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.*
import org.jetbrains.kotlin.fir.references.builder.buildImplicitThisReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.Name

private object OriginalDslBody : FirDeclarationDataKey()
private var FirAnonymousFunction.originalDslBody: FirBlock? by FirDeclarationDataRegistry.data(OriginalDslBody)

// Checkers must see the source lambda, including projected aliases and original argument types.
internal val FirAnonymousFunction.dslBody: FirBlock? get() = originalDslBody ?: body

internal class FirSqlPasses(private val calls: FirRuntimeCalls) {
    private val callbacks = setOf("where", "having", "orderBy", "cascade", "leftJoin", "innerJoin", "rightJoin", "fullJoin")

    fun returnType(symbol: FirNamedFunctionSymbol, arguments: List<FirExpression>): FirResolvedTypeRef? {
        if (symbol.name.asString() !in callbacks || !symbol.callableId.packageName.asString().startsWith("com.kotlinorm.orm.")) return null
        if (arguments.singleOrNull() !is FirAnonymousFunctionExpression) return null
        return symbol.fir.returnTypeRef as? FirResolvedTypeRef
    }

    fun rewrite(call: FirFunctionCall) {
        val lambda = (call.argumentList.arguments.singleOrNull() as? FirAnonymousFunctionExpression)
            ?.anonymousFunction ?: return
        val receiver = lambda.receiverParameter ?: return
        val type = (receiver.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return
        val body = lambda.body ?: return
        val tail = body.statements.singleOrNull() ?: return
        val expr = body.lastExpression() as? FirExpression ?: return
        fun scope() = buildThisReceiverExpression {
            coneTypeOrNull = type
            isImplicit = true
            calleeReference = buildImplicitThisReference { boundSymbol = receiver.symbol }
        }
        val scalar = ScalarPass(calls, lambda)
        val replacements = when (type.lookupTag.classId) {
            KTableForSelectClassId -> expr.projectionItems().map { item ->
                val value = item.projectionStatementOrNull() as? FirExpression ?: return
                val aliasCall = (value as? FirFunctionCall)?.takeIf {
                    it.callable()?.callableId?.classId == KTableForSelectClassId && it.calleeReference.name.asString() == "alias"
                }
                val alias = if (aliasCall == null) "" else
                    aliasCall.argumentList.arguments.singleOrNull()?.stringLiteralValue() ?: return
                val result = scalar.read(aliasCall?.explicitReceiver ?: value)?.takeIf { it.column } ?: return
                if (aliasCall == null && value !is FirPropertyAccessExpression) return
                calls.emit(value, "compiledProject", scope(), result.expression, calls.text(alias)) ?: return
            }
            KTableForSortClassId -> expr.projectionItems().map { item ->
                val value = item.projectionStatementOrNull() as? FirExpression ?: return
                val direction = (value as? FirFunctionCall)?.takeIf {
                    it.callable()?.callableId?.packageName?.asString()?.startsWith("com.kotlinorm.") == true &&
                        it.calleeReference.name.asString() in setOf("asc", "desc")
                }
                val result = scalar.read(direction?.explicitReceiver ?: value)?.takeIf { it.column } ?: return
                calls.emit(value, "compiledSort", scope(), result.expression,
                    calls.text(direction?.calleeReference?.name?.asString() ?: "asc")) ?: return
            }
            KTableForConditionClassId -> {
                val predicate = ConditionPass(scalar, ::scope).predicate(expr) ?: return
                listOf(calls.emit(expr, "compiledFilter", scope(), predicate) ?: return)
            }
            else -> return
        }
        if (replacements.isEmpty()) return
        lambda.originalDslBody = body
        lambda.replaceBody(buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            statements.addAll(replacements.dropLast(1))
            statements += if (tail is FirReturnExpression) buildReturnExpression {
                source = tail.source
                target = tail.target
                result = replacements.last()
            } else replacements.last()
        })
    }
}
