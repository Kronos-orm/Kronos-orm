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

import com.kotlinorm.compiler.fir.ide.hasProjectionNavigationHost
import com.kotlinorm.compiler.fir.lastExpression
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.KTableForSetClassId
import com.kotlinorm.compiler.utils.KTableForInsertSelectClassId
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.InsertFunctionNames
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildThisReceiverExpression
import org.jetbrains.kotlin.fir.references.builder.buildImplicitThisReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.ClassId

private object OriginalDslBody : FirDeclarationDataKey()
private var FirAnonymousFunction.originalDslBody: FirBlock? by FirDeclarationDataRegistry.data(OriginalDslBody)

// Checkers must see the source lambda, including projected aliases and original argument types.
internal val FirAnonymousFunction.dslBody: FirBlock? get() = originalDslBody ?: body

internal data class JoinRows(val sources: List<FirValueParameterSymbol>, val optional: Set<Int>)

private object JoinBindings : FirDeclarationDataKey()
internal var FirAnonymousFunction.joinRows: JoinRows? by FirDeclarationDataRegistry.data(JoinBindings)

internal class FirSqlPasses(private val calls: FirRuntimeCalls) {
    private val callbacks = setOf("set", "filter", "update", "where", "having", "orderBy", "cascade", "leftJoin", "innerJoin", "rightJoin", "fullJoin")

    fun returnType(symbol: FirNamedFunctionSymbol, arguments: List<FirExpression>): FirResolvedTypeRef? {
        val id = symbol.callableId
        val insert = id.classId == KSelectableClassId && symbol.name in InsertFunctionNames
        if (!insert && (symbol.name.asString() !in callbacks || !id.packageName.asString().startsWith("com.kotlinorm.orm."))) {
            return null
        }
        if (arguments.singleOrNull() !is FirAnonymousFunctionExpression) return null
        return symbol.fir.returnTypeRef as? FirResolvedTypeRef
    }

    fun rewrite(call: FirFunctionCall) {
        val lambda = (call.argumentList.arguments.singleOrNull() as? FirAnonymousFunctionExpression)
            ?.anonymousFunction ?: return
        val receiver = lambda.receiverParameter ?: return
        val type = (receiver.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return
        // IDE navigation and quick documentation must see the user's property symbols.
        // Assignment callbacks still need rewriting to enforce scoped writes to val fields.
        if (preserveSource(type.lookupTag.classId)) return
        val body = lambda.body ?: return
        fun scope() = buildThisReceiverExpression {
            coneTypeOrNull = type
            isImplicit = true
            calleeReference = buildImplicitThisReference { boundSymbol = receiver.symbol }
        }
        val rewritten = rewriteBody(lambda, type.lookupTag.classId, body, call.calleeReference.name.asString(), ::scope)
            ?: return
        lambda.originalDslBody = body
        lambda.replaceBody(rewritten)
    }

    private fun preserveSource(receiver: ClassId): Boolean =
        receiver != KTableForSetClassId && hasProjectionNavigationHost()

    private fun FirAnonymousFunction.rowBindings(isUpdate: Boolean): RowBindings {
        val local = valueParameters.map { it.symbol }
        val join = joinRows
        val optional = join?.optional?.mapNotNullTo(mutableSetOf()) { join.sources.getOrNull(it) }
        if (join != null && 0 in join.optional) optional?.addAll(local)
        return RowBindings(local + join?.sources.orEmpty(), isUpdate && local.size == 2, optional.orEmpty())
    }

    private fun rewriteBody(
        lambda: FirAnonymousFunction,
        receiver: ClassId,
        body: FirBlock,
        operation: String,
        scope: () -> FirExpression
    ): FirBlock? {
        val isUpdate = receiver == KTableForSetClassId && operation == "update"
        val scalar = ScalarPass(calls, lambda.rowBindings(isUpdate))
        if (receiver == KTableForSetClassId) {
            return WritePass(scalar, scope).assignments(body, isUpdate)
        }
        val tail = body.statements.singleOrNull() ?: return null
        val expr = body.lastExpression() as? FirExpression ?: return null
        val replacements = expressionCalls(receiver, expr, scalar, scope, lambda, operation == "filter")
            ?.takeIf { it.isNotEmpty() } ?: return null
        return buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            statements.addAll(replacements.dropLast(1))
            statements += if (tail is FirReturnExpression) buildReturnExpression {
                source = tail.source
                target = tail.target
                result = replacements.last()
            } else replacements.last()
        }
    }

    private fun expressionCalls(
        receiver: ClassId,
        expr: FirExpression,
        scalar: ScalarPass,
        scope: () -> FirExpression,
        lambda: FirAnonymousFunction,
        kotlinFilter: Boolean
    ): List<FirFunctionCall>? {
        return when (receiver) {
            KTableForInsertSelectClassId -> WritePass(scalar, scope).insert(expr)
            KTableForReferenceClassId, KTableForSelectClassId, KTableForSortClassId ->
                ReadPass(scalar, scope, lambda.valueParameters.singleOrNull()).collect(receiver, expr)
            KTableForConditionClassId -> {
                val predicate = ConditionPass(scalar, scope, kotlinFilter).predicate(expr) ?: return null
                listOf(calls.emit(expr, "compiledFilter", scope(), predicate) ?: return null)
            }
            else -> null
        }
    }
}
