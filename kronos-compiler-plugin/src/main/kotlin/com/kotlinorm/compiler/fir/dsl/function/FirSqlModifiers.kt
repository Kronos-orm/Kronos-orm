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

package com.kotlinorm.compiler.fir.dsl.function

import com.kotlinorm.compiler.fir.dsl.FirCallbackFlow
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.resolvers.Scalar
import com.kotlinorm.compiler.fir.transformers.FirPredicateTransformer
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.directLambda
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.SortAscendingFunctionName
import com.kotlinorm.compiler.utils.SortDescendingFunctionName
import com.kotlinorm.compiler.utils.SqlModifier
import com.kotlinorm.compiler.utils.WindowOrderByFunctionName
import com.kotlinorm.compiler.utils.WindowSortedByFunctionName
import com.kotlinorm.compiler.utils.WindowSortedByDescendingFunctionName
import com.kotlinorm.compiler.utils.SelectSortedByDescendingFunctionName
import com.kotlinorm.compiler.utils.WindowPartitionByFunctionName
import com.kotlinorm.compiler.utils.WindowScopeClassId
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.builder.buildProperty
import org.jetbrains.kotlin.fir.declarations.impl.FirResolvedDeclarationStatusImpl
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirLocalPropertySymbol
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.name.Name




private object AggregateConditionKey : org.jetbrains.kotlin.GeneratedDeclarationKey()

/** Build a complete modifier chain without changing either source lambda. */
internal class FirSqlModifiers(private val scalar: FirScalarExpressionResolver) {
    private val calls get() = scalar.calls

    /**
     * Build the SQL function and its modifiers from the outside of the Kotlin call chain.
     * Validate the complete combination before emitting helpers, then keep aggregate ordering
     * separate from the PARTITION BY and ORDER BY clauses of OVER.
     */
    fun resolve(call: FirFunctionCall): Scalar? {
        val chain = call.sqlCallChain()
        if (chain.duplicate != null || chain.base.sqlModifier() != null) return null
        if (chain.base.functionSymbol == null) return null
        val kind = chain.base.sqlFunctionKind()
        if (!kind.allowed.containsAll(chain.parts.keys) || kind.required?.let { it !in chain.parts } == true) return null
        val scope = call.dispatchReceiver ?: return null
        val function = scalar.read(chain.base)?.expression ?: return null
        val over = chain.parts[SqlModifier.OVER]
        var result: FirExpression = calls.emit(call, CompiledHelper.MODIFIERS, scope, function,
            calls.text(if (over == null) "" else "over")) ?: return null
        for (key in listOf(SqlModifier.ORDER, SqlModifier.WITHIN)) {
            val part = chain.parts[key] ?: continue
            result = items(result, key.method, part, part.callable()?.callableId?.callableName == SelectSortedByDescendingFunctionName) ?: return null
        }
        if (over != null) {
            val body = over.lambda()?.body ?: return null
            for (statement in body.statements) {
                val part = statement.projectionStatementOrNull() as? FirFunctionCall ?: return null
                val id = part.callable()?.callableId ?: return null
                if (id.classId != WindowScopeClassId) return null
                val clause = when (id.callableName.asString()) {
                    WindowPartitionByFunctionName -> WindowPartitionByFunctionName
                    WindowSortedByFunctionName, WindowSortedByDescendingFunctionName, WindowOrderByFunctionName -> "windowOrder"
                    else -> return null
                }
                result = items(
                    result,
                    clause,
                    part,
                    part.callable()?.callableId?.callableName?.asString() == WindowSortedByDescendingFunctionName
                ) ?: return null
            }
        }
        chain.parts[SqlModifier.FILTER]?.let { result = filter(result, it) ?: return null }
        return Scalar(calls.emit(call, CompiledHelper.MODIFIED_FUNCTION, result) ?: return null, true)
    }

    private fun FirFunctionCall.lambda() =
        argumentList.arguments.singleOrNull()?.directLambda()

    /**
     * Append ordered operands to a modifier. Recognize asc and desc only from the DSL scopes
     * that declare them, and default to ascending when the operand has no direction.
     */
    private fun items(
        start: FirExpression,
        clause: String,
        part: FirFunctionCall,
        defaultDescending: Boolean = false
    ): FirExpression? {
        var result = start
        val args = part.argumentList.arguments.flatMap {
            if (it is FirVarargArgumentsExpression) it.arguments else listOf(it)
        }
        for (arg in args) {
            val id = (arg as? FirFunctionCall)?.callable()?.callableId
            val direction = id?.callableName?.takeIf {
                (it == SortAscendingFunctionName || it == SortDescendingFunctionName) && id.classId in orderingScopes
            }
            val operand = if (direction == null) arg else arg.explicitReceiver ?: return null
            val value = scalar.read(operand)?.takeIf { it.column } ?: return null
            val directionName = direction ?: if (defaultDescending) SortDescendingFunctionName else SortAscendingFunctionName
            result = calls.emit(arg, CompiledHelper.MODIFIER_ITEM, result, calls.text(clause),
                calls.text(directionName.asString()), value.expression) ?: return null
        }
        return result
    }

    /**
     * Move the aggregate FILTER body into a block that returns a single condition collector.
     * All comparisons share that collector so parameter names and bindings remain consistent.
     * A callback that still needs its own receiver or return target cannot be inlined here.
     */
    private fun filter(start: FirExpression, part: FirFunctionCall): FirExpression? {
        val lambda = part.lambda() ?: return null
        val body = lambda.body ?: return null
        val tail = body.statements.lastOrNull() as? FirReturnExpression
        if (body.escapes(lambda, allowReceiver = true, ignoredReturn = tail)) return null
        val init = calls.emit(part, CompiledHelper.AGGREGATE_CONDITION, part.dispatchReceiver ?: return null) ?: return null
        val local = buildProperty {
            resolvePhase = FirResolvePhase.BODY_RESOLVE
            moduleData = calls.session.moduleData
            origin = FirDeclarationOrigin.Plugin(AggregateConditionKey)
            isLocal = true
            isVar = false
            status = FirResolvedDeclarationStatusImpl(Visibilities.Local, Modality.FINAL, EffectiveVisibility.Local)
            name = aggregateConditionName
            symbol = FirLocalPropertySymbol()
            returnTypeRef = buildResolvedTypeRef { coneType = init.resolvedType }
            initializer = init
        }
        fun scope() = buildPropertyAccessExpression {
            coneTypeOrNull = init.resolvedType
            calleeReference = buildResolvedNamedReference {
                name = local.name
                resolvedSymbol = local.symbol
            }
        }
        val transformer = FirPredicateTransformer(scalar, ::scope, kotlinFilter = false)
        val rewritten = FirCallbackFlow(lambda, calls.session.builtinTypes.unitType.coneType, scalar, true) { expr, prefix ->
            (prefix + expr).map {
                val predicate = transformer.predicate(it) ?: return@FirCallbackFlow null
                calls.emit(it, CompiledHelper.FILTER, scope(), predicate) ?: return@FirCallbackFlow null
            }
        }.rewrite(body) ?: return null

        // This block is evaluated as the second argument, after the aggregate and its ordering.
        // The final lambda return is now a discarded Unit; keep Kotlin statements in source order.
        val condition = buildBlock {
            source = part.source
            coneTypeOrNull = init.resolvedType
            statements += local
            statements.addAll(rewritten.statements)
            val last = statements.lastOrNull() as? FirReturnExpression
            if (last != null && last.target.labeledElement === lambda) {
                statements[statements.lastIndex] = last.result
            }
            statements += scope()
        }
        if (condition.escapes(lambda)) return null
        return calls.emit(part, CompiledHelper.MODIFIER_PREDICATE, start, condition)
    }

    private companion object {
        // The generated local holds the aggregate FILTER predicate until the modifier is built.
        val aggregateConditionName = Name.identifier("aggregateCondition")
        val orderingScopes = setOf(WindowScopeClassId, KTableForSelectClassId, KTableForSortClassId)
    }
}

/**
 * Detect statements that would become invalid after removing the enclosing lambda.
 * While planning the rewrite, allow the receiver and terminal return that the rewrite will
 * replace. Before installing the resulting block, verify that neither is still referenced.
 */
private fun FirElement.escapes(
    lambda: FirAnonymousFunction, allowReceiver: Boolean = false, ignoredReturn: FirReturnExpression? = null
): Boolean {
    val receiver = if (allowReceiver) null else lambda.receiverParameter?.symbol
    var found = false
    accept(object : FirDefaultVisitorVoid() {
        override fun visitElement(element: FirElement) {
            if (element is FirReturnExpression && element !== ignoredReturn && element.target.labeledElement === lambda ||
                element is FirThisReceiverExpression && receiver != null && element.calleeReference.boundSymbol == receiver
            ) found = true
            if (!found) element.acceptChildren(this)
        }
    })
    return found
}
