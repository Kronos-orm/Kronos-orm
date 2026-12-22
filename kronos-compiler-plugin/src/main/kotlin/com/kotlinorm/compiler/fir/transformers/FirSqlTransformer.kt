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

package com.kotlinorm.compiler.fir.transformers

import com.kotlinorm.compiler.fir.dsl.FirCallbackFlow
import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.ide.hasProjectionNavigationHost
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.projection.isJoinPredicate
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.fir.utils.bindNestedCorrelatedRows
import com.kotlinorm.compiler.fir.utils.correlatedRows
import com.kotlinorm.compiler.fir.utils.callbackCandidates
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.directLambda
import com.kotlinorm.compiler.fir.utils.hasCompiledDslBody
import com.kotlinorm.compiler.fir.utils.installDslBody
import com.kotlinorm.compiler.fir.utils.isKotlinCollectionFactory
import com.kotlinorm.compiler.fir.utils.isConditionCallback
import com.kotlinorm.compiler.fir.utils.receiverClassId
import com.kotlinorm.compiler.fir.utils.rowBindings
import com.kotlinorm.compiler.utils.DslReceiverClassIds
import com.kotlinorm.compiler.utils.FilterFunctionName
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KTableForInsertSelectClassId
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSetClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.UpdateFunctionName
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import com.kotlinorm.compiler.utils.isOrmOperation
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildThisReceiverExpression
import org.jetbrains.kotlin.fir.references.builder.buildImplicitThisReference
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.receiverType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId

/**
 * Dispatches a resolved DSL lambda by its table receiver and installs the completed body.
 *
 * ```kotlin
 * User().filter { it.age >= 18 }.map { [it.id] }
 * ```
 *
 * Dispatch by resolved receiver
 *
 * ```text
 * filter → KTableForCondition → FirPredicateTransformer
 * map    → KTableForSelect    → FirSelectionTransformer
 * ```
 *
 * Each callback is replaced as a unit. Keep the original body for source diagnostics and IDE
 * navigation.
 */
internal class FirSqlTransformer(private val calls: FirRuntimeCalls) {
    private val rewrittenCallbackModes = mutableMapOf<FirAnonymousFunction, CallbackMode>()
    private val correlatedRowsAtRewrite = mutableMapOf<FirAnonymousFunction, Set<FirValueParameterSymbol>>()

    fun accepts(lambda: FirAnonymousFunction): Boolean {
        val receiver = lambda.receiverClassId()
        return receiver in DslReceiverClassIds || receiver?.isJoinSourceClassId() == true
    }

    /**
     * Intercept only calls with a resolved callback and a declared DSL receiver. The original
     * return type keeps this interception transparent even for user functions accepting DSL lambdas.
     */
    fun returnType(symbol: FirNamedFunctionSymbol, arguments: List<FirExpression>): FirResolvedTypeRef? {
        if (arguments.isEmpty() || symbol.callableId.packageName == KotlinStdlib.root) return null
        // Includes type aliases and user-defined helper functions accepting the same DSL.
        if (symbol.fir.valueParameters.none { parameter ->
                val type = (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType
                val receiver = type?.fullyExpandedType(calls.session)?.receiverType(calls.session) as? ConeClassLikeType
                receiver?.lookupTag?.classId in DslReceiverClassIds ||
                    receiver?.lookupTag?.classId?.isJoinSourceClassId() == true
            }) return null
        // At candidate selection a trailing lambda may not yet have a receiver type.
        // Its parameter gives us enough information to request rewriting after call completion.
        if (arguments.none { arg -> arg.directLambda() != null || arg.callbackCandidates().any { accepts(it.lambda) } }) {
            return null
        }
        return symbol.fir.returnTypeRef as? FirResolvedTypeRef
    }

    /**
     * A resolved callback stored in a val can leave its scope through a collection or pair.
     * Request call completion for these uses so the callback is compiled before the consumer
     * loses access to its declaration. The generic collection or pair keeps its declared type.
     */
    fun hasStoredCallbackArgument(
        callable: CallableId,
        receiver: FirExpression?,
        arguments: List<FirExpression>
    ): Boolean {
        val inputs = when {
            callable == KotlinStdlib.to -> listOfNotNull(receiver) + arguments
            callable.isKotlinCollectionFactory() -> arguments
            else -> return false
        }
        return inputs.any { it.callbackCandidates().any { candidate -> candidate.reusable && accepts(candidate.lambda) } }
    }

    /**
     * Use the selected callable to separate filter and update semantics from a general callback.
     * A predicate passed by reference can have multiple consumers, so preserve its declared contract.
     */
    fun rewrite(call: FirFunctionCall, original: FirNamedFunctionSymbol) {
        // During refinement the temporary callee can still carry a named-argument
        // diagnostic. Resolve the DSL operation from the selected overload.
        val mode = original.callableId.callbackMode()
        for (argument in call.argumentList.arguments) {
            for ((lambda, reusable) in argument.callbackCandidates()) {
                val sharedPredicate = reusable && lambda.isConditionCallback()
                rewrite(lambda, if (sharedPredicate) CallbackMode.REUSABLE else mode)
            }
        }
    }

    /** A direct invoke has no enclosing clause from which to infer filter or update semantics. */
    fun rewrite(lambda: FirAnonymousFunction) = rewrite(lambda, CallbackMode.REUSABLE)

    /**
     * Replace the callback after its receiver, body and complete lowering are available.
     * IDE sessions can keep the original property symbols for navigation. Scoped writes still
     * require lowering there because a SQL assignment can target a read-only model property.
     */
    private fun rewrite(lambda: FirAnonymousFunction, mode: CallbackMode) {
        bindNestedCallbacks(lambda, mode)
        val type = rewriteReceiverType(lambda) ?: return
        val receiver = lambda.receiverParameter ?: return
        val body = lambda.dslBody ?: return
        // Each emitted call needs a distinct this expression bound to the original receiver.
        fun scope() = buildThisReceiverExpression {
            coneTypeOrNull = type
            isImplicit = true
            calleeReference = buildImplicitThisReference { boundSymbol = receiver.symbol }
        }
        val rewritten = rewriteBody(lambda, type.lookupTag.classId, body, mode, ::scope)
            ?: return
        lambda.installDslBody(rewritten)
        correlatedRowsAtRewrite[lambda] = lambda.correlatedRows.orEmpty()
    }

    /**
     * Bind outer rows before considering whether the enclosing callback has already
     * been rewritten. Nested SQL predicates can gain a correlated row independently.
     */
    private fun bindNestedCallbacks(lambda: FirAnonymousFunction, mode: CallbackMode) {
        rewrittenCallbackModes[lambda] = mode
        for (nested in lambda.bindNestedCorrelatedRows()) {
            rewrite(nested, rewrittenCallbackModes[nested] ?: CallbackMode.REUSABLE)
        }
    }

    /** Keep navigation symbols in IDE sessions except where scoped writes require lowering. */
    private fun rewriteReceiverType(lambda: FirAnonymousFunction): ConeClassLikeType? {
        if (lambda.valueParameters.isEmpty()) return null
        if (lambda.hasCompiledDslBody && correlatedRowsAtRewrite[lambda] == lambda.correlatedRows.orEmpty()) return null
        val ref = lambda.receiverParameter?.typeRef as? FirResolvedTypeRef ?: return null
        val type = ref.coneType as? ConeClassLikeType ?: return null
        val id = type.lookupTag.classId
        return type.takeIf { id in DslReceiverClassIds && !preserveSource(id, lambda) }
    }

    private fun preserveSource(receiver: ClassId, lambda: FirAnonymousFunction): Boolean =
        receiver != KTableForSetClassId && hasProjectionNavigationHost(lambda.source)

    /**
     * Capture row symbols once, including joined rows. Assignments need their own traversal.
     * Other clauses use the shared callback walker to route each result position to its collector.
     */
    private fun rewriteBody(
        lambda: FirAnonymousFunction,
        receiver: ClassId,
        body: FirBlock,
        mode: CallbackMode,
        scope: () -> FirExpression
    ): FirBlock? {
        val isUpdate = receiver == KTableForSetClassId && mode == CallbackMode.UPDATE
        val scalar = FirScalarExpressionResolver(
            calls, lambda.rowBindings(isUpdate), insertSelect = receiver == KTableForInsertSelectClassId
        )
        // An assignment records a write at its original position, even when it is not a return value.
        if (receiver == KTableForSetClassId) {
            return FirMutationTransformer(scalar, scope).assignments(body, isUpdate)
        }
        val type = (lambda.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return null
        val row = lambda.valueParameters.singleOrNull()
        val collect: (FirExpression, List<FirExpression>) -> List<FirFunctionCall>? = when (receiver) {
            KTableForInsertSelectClassId ->
                FirInsertSelectTransformer(scalar, scope, row).let { transformer ->
                    { expr, _ -> transformer.collect(expr) }
                }
            KTableForReferenceClassId, KTableForSelectClassId, KTableForSortClassId ->
                FirSelectionTransformer(scalar, scope, row).let { transformer ->
                    { expr, _ -> transformer.collect(receiver, expr) }
                }
            KTableForConditionClassId ->
                FirPredicateTransformer(
                    scalar, scope,
                    kotlinFilter = mode == CallbackMode.FILTER,
                    kotlinEquality = mode != CallbackMode.REUSABLE && mode != CallbackMode.JOIN_ON
                )::collect
            else -> return null
        }
        // All result-producing callbacks share the same branch and early-return traversal.
        return FirCallbackFlow(
            lambda, type, scalar,
            condition = receiver == KTableForConditionClassId,
            preserveDeclaredBooleanResult = mode == CallbackMode.REUSABLE,
            emitEmptyCondition = { expr -> calls.emit(expr, CompiledHelper.FILTER, scope(), expr) },
            emit = collect
        ).rewrite(body)
    }
}

/** Which call-site semantics can safely be applied to a callback body? */
private enum class CallbackMode {
    /** Reusable predicates may run in several clause types or be called directly. Preserve their declared result. */
    REUSABLE,
    CLAUSE,
    JOIN_ON,
    FILTER,
    UPDATE
}

private fun CallableId.callbackMode(): CallbackMode = when {
    !isOrmOperation() -> CallbackMode.REUSABLE
    isJoinPredicate() -> CallbackMode.JOIN_ON
    callableName == FilterFunctionName -> CallbackMode.FILTER
    callableName == UpdateFunctionName -> CallbackMode.UPDATE
    else -> CallbackMode.CLAUSE
}
