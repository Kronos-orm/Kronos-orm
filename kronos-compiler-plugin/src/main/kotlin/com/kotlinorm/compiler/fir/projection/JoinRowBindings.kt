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

import com.kotlinorm.compiler.fir.utils.JoinRows
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.joinRows
import com.kotlinorm.compiler.utils.JoinSelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.JoinSelectConstructorProjectionCallableId
import com.kotlinorm.compiler.utils.JoinedConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.JoinStep
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.resolve.calls.candidate.CallInfo
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.CallableId


/**
 * Follow immutable local aliases declared within this JOIN scope. Stop at its first
 * non-property expression and reject mutable, delegated, captured, or cyclic aliases
 * because their initializer does not prove the query source at the point of use.
 */
private fun FirExpression?.joinInitializer(
    scope: KtSourceElement?,
    visited: MutableSet<FirPropertySymbol>
): FirExpression? {
    var current = this
    while (current is FirPropertyAccessExpression) {
        val symbol = current.callable() as? FirPropertySymbol ?: return null
        val property = symbol.fir
        if (!property.isLocal || property.isVar || property.delegate != null || !visited.add(symbol)) return null
        val source = property.source ?: return null
        if (scope == null || source.startOffset < scope.startOffset || source.endOffset > scope.endOffset) return null
        current = property.initializer
    }
    return current
}

/** Only resolved Core JOIN methods can carry an ON predicate. */
internal fun CallableId.isJoinPredicate(): Boolean =
    classId?.isJoinSourceClassId() == true &&
        callableName in JoinStep.predicates

/**
 * Bind a JOIN callback to the rows in its receiver chain. A projection or subsequent clause
 * requires a completed JOIN. An ON predicate may see a prefix and the right operand being
 * added, before the current JOIN has extended either side with nulls.
 */
internal fun CallInfo.bindJoinRows(onPredicate: Boolean) {
    val lambda = (arguments.singleOrNull() as? FirAnonymousFunctionExpression)?.anonymousFunction ?: return
    val join = nearestJoinSourceLambda() ?: return
    val receiver = explicitReceiver ?: (callSite as? FirFunctionCall)?.dispatchReceiver
    val steps = joinsFromReceiver(receiver, join, onPredicate) ?: return
    val sources = join.valueParameters.map { it.symbol }
    val operandCount = steps.size + if (onPredicate) 2 else 1
    if (operandCount > sources.size) return
    // A raw nested operand contributes multiple row parameters but requires one JOIN call.
    // All declared symbols remain valid operands. A chain with fewer steps cannot prove
    // per-leaf null extension without the raw operand's separate source shape.
    val optional = if (operandCount == sources.size) nullExtendedRows(steps) else emptySet()
    lambda.joinRows = JoinRows(sources, optional)
}

/**
 * Follow resolved JOIN calls from latest to earliest, through any local aliases. The chain must
 * terminate at this JOIN DSL's receiver rather than a separate captured query. An initial ON call
 * uses the implicit receiver and has no earlier JOIN stages.
 */
private fun joinsFromReceiver(
    receiver: FirExpression?,
    join: FirAnonymousFunction,
    onPredicate: Boolean
): List<JoinStep>? {
    if (receiver == null) return emptyList<JoinStep>().takeIf { onPredicate }
    val steps = mutableListOf<JoinStep>()
    val visited = mutableSetOf<FirPropertySymbol>()
    val scope = join.body?.source ?: join.source
    var current = receiver.joinInitializer(scope, visited)
    while (current is FirFunctionCall) {
        if (!current.collectJoinStep(steps)) return null
        current = (current.explicitReceiver ?: current.dispatchReceiver).joinInitializer(scope, visited)
    }
    // The presence of the receiver by symbol also rules out a failed alias lookup.
    val sourceReceiver = current as? FirThisReceiverExpression ?: return null
    if (sourceReceiver.calleeReference.boundSymbol != join.receiverParameter?.symbol) return null
    return steps
}

/** Skip query-level clauses but reject chains that leave the current JOIN DSL. */
private fun FirFunctionCall.collectJoinStep(steps: MutableList<JoinStep>): Boolean {
    val id = callable()?.callableId ?: return false
    if (id.classId?.isJoinSourceClassId() != true) {
        return id.classId == JoinedSelectQueryClassId || id.classId == JoinedConstructorSelectClauseClassId ||
            id == JoinSelectGeneratedProjectionCallableId || id == JoinSelectConstructorProjectionCallableId
    }
    JoinStep.byName[id.callableName]?.let { steps += it }
    return true
}

/** Apply earlier JOINs in source order so each step knows the prefix it can null-extend. */
private fun nullExtendedRows(newestFirst: List<JoinStep>): Set<Int> = buildSet {
    newestFirst.asReversed().forEachIndexed { index, step ->
        if (step.extendsRight) add(index + 1)
        if (step.extendsLeft) addAll(0..index)
    }
}

internal fun CallInfo.nearestJoinSourceLambda(): FirAnonymousFunction? =
    containingDeclarations.asReversed()
        .filterIsInstance<FirAnonymousFunction>()
        .firstOrNull { it.joinSourceReceiverType() != null }

internal fun FirAnonymousFunction.joinSourceReceiverType(): ConeClassLikeType? =
    ((receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType)
        ?.takeIf { it.lookupTag.classId.isJoinSourceClassId() }
