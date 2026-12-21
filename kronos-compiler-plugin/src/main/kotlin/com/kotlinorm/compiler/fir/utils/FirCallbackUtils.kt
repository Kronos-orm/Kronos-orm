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

package com.kotlinorm.compiler.fir.utils


import com.kotlinorm.compiler.fir.dsl.RowBindings
import com.kotlinorm.compiler.utils.DslReceiverClassIds
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirCheckNotNullCall
import org.jetbrains.kotlin.fir.expressions.FirElvisExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef

private object OriginalDslBody : FirDeclarationDataKey()
private var FirAnonymousFunction.originalDslBody: FirBlock? by FirDeclarationDataRegistry.data(OriginalDslBody)

// Checkers must see the source lambda, including projected aliases and original argument types.
internal val FirAnonymousFunction.dslBody: FirBlock? get() = originalDslBody ?: body

internal val FirAnonymousFunction.hasCompiledDslBody: Boolean get() = originalDslBody != null

internal fun FirAnonymousFunction.installDslBody(rewritten: FirBlock) {
    // Re-lowering can add newly discovered correlated rows. Preserve the original source tree.
    if (originalDslBody == null) originalDslBody = body
    replaceBody(rewritten)
}

internal data class JoinRows(val sources: List<FirValueParameterSymbol>, val optional: Set<Int>)

private object CorrelatedRows : FirDeclarationDataKey()
internal var FirAnonymousFunction.correlatedRows: Set<FirValueParameterSymbol>? by
    FirDeclarationDataRegistry.data(CorrelatedRows)

/** Attach surrounding SQL rows to nested callbacks before the outer callback is replaced. */
internal fun FirAnonymousFunction.bindNestedCorrelatedRows(): List<FirAnonymousFunction> {
    val path = mutableListOf<FirAnonymousFunction>()
    val changed = mutableListOf<FirAnonymousFunction>()
    path += this
    (dslBody ?: body)?.accept(object : org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid() {
        /** Follow nested callbacks and attach only the source symbols visible in this lexical scope. */
        override fun visitElement(element: org.jetbrains.kotlin.fir.FirElement) {
            if (element is org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression) {
                val nested = element.anonymousFunction
                val owners = path.filter { owner ->
                    val receiver = owner.receiverClassId()
                    receiver in DslReceiverClassIds || receiver?.isJoinSourceClassId() == true
                }
                if (nested !== this@bindNestedCorrelatedRows && nested.receiverClassId() in DslReceiverClassIds) {
                    // A post-JOIN clause has only one local parameter. Its other sources
                    // live on the JOIN callback and must cross each subquery boundary.
                    val sources = buildSet {
                        addAll(nested.correlatedRows.orEmpty())
                        for (owner in owners) {
                            owner.valueParameters.mapTo(this) { it.symbol }
                            addAll(owner.joinRows?.sources.orEmpty())
                            addAll(owner.correlatedRows.orEmpty())
                        }
                    }
                    if (sources != nested.correlatedRows) {
                        nested.correlatedRows = sources
                        changed += nested
                    }
                }
                path += nested
                (nested.dslBody ?: nested.body)?.accept(this)
                path.removeAt(path.lastIndex)
                return
            }
            element.acceptChildren(this)
        }
    })
    return changed
}

private object JoinBindings : FirDeclarationDataKey()
internal var FirAnonymousFunction.joinRows: JoinRows? by FirDeclarationDataRegistry.data(JoinBindings)

internal fun FirExpression.directLambda(): FirAnonymousFunction? =
    (argumentValue() as? FirAnonymousFunctionExpression)?.anonymousFunction

/** Resolve the callback when all statically known paths lead to a single lambda. */
internal fun FirExpression.callback(): FirAnonymousFunction? =
    callbackCandidates().singleOrNull()?.lambda

internal fun FirAnonymousFunction.receiverClassId() =
    ((receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType)?.lookupTag?.classId

internal fun FirAnonymousFunction.isConditionCallback() = receiverClassId() == KTableForConditionClassId

internal data class ScopeFunctionBinding(val receiver: FirExpression, val alias: FirBasedSymbol<*>)

/** Identify the symbol to which a Kotlin scope function binds its receiver. */
internal fun FirFunctionCall.scopeFunctionBinding(): ScopeFunctionBinding? {
    val id = callable()?.callableId ?: return null
    val args = argumentList.arguments
    val receiver = when (id) {
        KotlinStdlib.withFunction -> args.firstOrNull()
        KotlinStdlib.applyFunction, KotlinStdlib.runFunction, KotlinStdlib.letFunction, KotlinStdlib.alsoFunction ->
            explicitReceiver
        else -> null
    } ?: return null
    val lambda = (args.lastOrNull()?.projectionStatementOrNull() as? FirAnonymousFunctionExpression)
        ?.anonymousFunction ?: return null
    val alias = when (id) {
        KotlinStdlib.letFunction, KotlinStdlib.alsoFunction -> lambda.valueParameters.singleOrNull()?.symbol
        else -> lambda.receiverParameter?.symbol
    } ?: return null
    return ScopeFunctionBinding(receiver, alias)
}

/** Capture row identities and nullable join sources once for the resolved callback. */
internal fun FirAnonymousFunction.rowBindings(isUpdate: Boolean, outerRows: Set<FirValueParameterSymbol> = emptySet()): RowBindings {
    val local = valueParameters.map { it.symbol }
    val join = joinRows
    val optional = join?.optional?.mapNotNullTo(mutableSetOf()) { join.sources.getOrNull(it) }
    if (join != null && 0 in join.optional) optional?.addAll(local)
    return RowBindings(local + join?.sources.orEmpty(), isUpdate && local.size == 2, optional.orEmpty(), correlatedRows.orEmpty() + outerRows)
}

/** Build an access to the current row for an unbound reference such as User::id. */
internal fun FirValueParameter.accessForProperty(
    origin: FirExpression,
    property: FirPropertySymbol
): FirExpression? {
    val type = (returnTypeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return null
    if (property.callableId?.classId != type.lookupTag.classId) return null
    return buildPropertyAccessExpression {
        source = origin.source
        coneTypeOrNull = type
        calleeReference = buildResolvedNamedReference {
            source = origin.source
            name = this@accessForProperty.name
            resolvedSymbol = this@accessForProperty.symbol
        }
    }
}


internal data class CallbackCandidate(val lambda: FirAnonymousFunction, val reusable: Boolean)

/**
 * Locate lambdas the current compilation can rewrite, including branches that select a callback.
 * Kotlin still chooses the branch at runtime. A local val can be used by more than one clause,
 * so its initializer always uses the reusable callback contract.
 */
internal fun FirExpression.callbackCandidates(): List<CallbackCandidate> {
    directLambda()?.let { return listOf(CallbackCandidate(it, reusable = false)) }
    return CallbackCollector().collect(this)
}

/**
 * Keep one ordered result per callback identity. A lambda reached both directly
 * and through a stored alias must retain the reusable contract in either order.
 * This state belongs to one argument traversal and cannot leak into another call.
 */
private class CallbackCollector {
    private val callbacks = linkedMapOf<FirAnonymousFunction, Boolean>()
    private val visitedAliases = mutableSetOf<FirPropertySymbol>()

    fun collect(argument: FirExpression): List<CallbackCandidate> {
        visit(argument, reusable = false)
        return callbacks.map { (lambda, reusable) -> CallbackCandidate(lambda, reusable) }
    }

    /**
     * Follow expression wrappers without entering the body of a selected callback.
     * A vararg carries independent values, whereas a branch contributes only its
     * result. Other expressions cannot supply a source lambda for rewriting.
     */
    private fun visit(value: FirExpression?, reusable: Boolean) {
        when (value) {
            is FirAnonymousFunctionExpression -> {
                val lambda = value.anonymousFunction
                // Once shared, even a later direct reference must keep this callback reusable.
                callbacks[lambda] = reusable || callbacks[lambda] == true
            }
            is FirWrappedArgumentExpression -> visit(value.expression, reusable)
            is FirVarargArgumentsExpression -> value.arguments.forEach { visit(it, reusable) }
            is FirSmartCastExpression -> visit(value.originalExpression, reusable)
            is FirCheckNotNullCall -> visit(value.argumentList.arguments.singleOrNull(), reusable)
            is FirPropertyAccessExpression -> visitAlias(value)
            else -> visitResult(value, reusable)
        }
    }

    /** Only a stable local val can identify the same callback at every read. */
    private fun visitAlias(value: FirPropertyAccessExpression) {
        val symbol = value.callable() as? FirPropertySymbol ?: return
        val property = symbol.fir
        if (!property.isLocal || property.isVar || property.delegate != null) return
        if (visitedAliases.add(symbol)) visit(property.initializer, reusable = true)
    }

    /**
     * Visit all potential callback results in source order. Conditions, earlier
     * statements and finally blocks affect control flow but cannot supply the
     * selected callback, so leave them to Kotlin's ordinary evaluation.
     */
    private fun visitResult(value: FirExpression?, reusable: Boolean) {
        when (value) {
            is FirBlock -> visit(value.resultOrNull(), reusable)
            is FirWhenExpression -> value.branches.forEach { visit(it.result.resultOrNull(), reusable) }
            is FirElvisExpression -> {
                visit(value.lhs, reusable)
                visit(value.rhs, reusable)
            }
            is FirTryExpression -> {
                // A catch can yield a different callback from the successful try expression.
                visit(value.tryBlock.resultOrNull(), reusable)
                value.catches.forEach { visit(it.block.resultOrNull(), reusable) }
            }
            else -> Unit
        }
    }

    /** A jump out of the caller yields no callback at this call site. */
    private fun FirBlock.resultOrNull(): FirExpression? =
        (statements.lastOrNull() as? FirExpression)?.takeUnless { it is FirReturnExpression }
}
