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
        val body = lambda.body ?: return
        fun scope() = buildThisReceiverExpression {
            coneTypeOrNull = type
            isImplicit = true
            calleeReference = buildImplicitThisReference { boundSymbol = receiver.symbol }
        }
        val isUpdate = type.lookupTag.classId == KTableForSetClassId && call.calleeReference.name.asString() == "update"
        val rows = RowBindings(lambda.valueParameters.map { it.symbol }, isUpdate && lambda.valueParameters.size == 2)
        val scalar = ScalarPass(calls, rows)
        val writes = WritePass(scalar, ::scope)
        if (type.lookupTag.classId == KTableForSetClassId) {
            val rewritten = writes.assignments(body, isUpdate) ?: return
            lambda.originalDslBody = body
            lambda.replaceBody(rewritten)
            return
        }
        val tail = body.statements.singleOrNull() ?: return
        val expr = body.lastExpression() as? FirExpression ?: return
        val replacements = when (type.lookupTag.classId) {
            KTableForInsertSelectClassId -> writes.insert(expr) ?: return
            KTableForReferenceClassId, KTableForSelectClassId, KTableForSortClassId ->
                ReadPass(scalar, ::scope).collect(type.lookupTag.classId, expr) ?: return
            KTableForConditionClassId -> {
                val predicate = ConditionPass(scalar, ::scope, call.calleeReference.name.asString() == "filter").predicate(expr) ?: return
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
