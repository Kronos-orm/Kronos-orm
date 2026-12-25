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
import com.kotlinorm.compiler.utils.SelectOrderByDescFunctionName
import com.kotlinorm.compiler.utils.SelectSortingFunctionNames
import com.kotlinorm.compiler.utils.SortAscendingFunctionName
import com.kotlinorm.compiler.utils.SortDescendingFunctionName
import com.kotlinorm.compiler.utils.SqlCallChain
import com.kotlinorm.compiler.utils.SqlModifier
import com.kotlinorm.compiler.utils.WindowPartitionByFunctionName
import com.kotlinorm.compiler.utils.WindowScopeClassId
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.builder.buildProperty
import org.jetbrains.kotlin.fir.declarations.impl.FirResolvedDeclarationStatusImpl
import org.jetbrains.kotlin.fir.expressions.FirBlock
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
        if (!chain.isSupported()) return null
        val base = scalar.read(chain.base) ?: return null
        val start = beginModifiers(call, chain, base) ?: return null
        val ordered = aggregateOrdering(start, chain) ?: return null
        val windowed = windowClauses(ordered, chain.parts[SqlModifier.OVER]) ?: return null
        return finishModifiers(call, windowed, chain.parts[SqlModifier.FILTER])
    }

    /**
     * An absent FILTER leaves the expression intact. A malformed FILTER rejects the chain.
     * Runtime checks the bound predicate for this invocation, but a parent expression must
     * never cache a filtered subtree on the assumption that the predicate stays constant.
     */
    private fun finishModifiers(
        call: FirFunctionCall,
        windowed: ModifierExpression,
        predicate: FirFunctionCall?
    ): Scalar? {
        val value = if (predicate == null) windowed.expression else filter(windowed.expression, predicate) ?: return null
        val site = windowed.cacheSite(call)
        val expression = calls.emit(call, CompiledHelper.MODIFIED_FUNCTION, value, site ?: calls.text("")) ?: return null
        return Scalar(
            expression, column = true,
            cacheable = site != null && predicate == null,
            requiresBindings = windowed.requiresBindings
        )
    }

    /** Ask for a binding-aware site only when every modifier operand is eligible for reuse. */
    private fun ModifierExpression.cacheSite(call: FirFunctionCall): FirExpression? =
        if (cacheable) scalar.cacheSite(call, "modifier", requiresBindings) else null

    /** Match the whole chain against the same allowed and required clauses used by diagnostics. */
    private fun SqlCallChain<FirFunctionCall>.isSupported(): Boolean {
        if (duplicate != null || base.sqlModifier() != null || base.functionSymbol == null) return false
        val kind = base.sqlFunctionKind()
        val required = kind.required
        return kind.allowed.containsAll(parts.keys) && (required == null || required in parts)
    }

    /** Mark OVER even for an empty window body so the runtime can emit OVER (). */
    private fun beginModifiers(
        call: FirFunctionCall,
        chain: SqlCallChain<FirFunctionCall>,
        base: Scalar
    ): ModifierExpression? {
        val scope = call.dispatchReceiver ?: return null
        val window = if (SqlModifier.OVER in chain.parts) "over" else ""
        return ModifierExpression(
            calls.emit(
                call, CompiledHelper.MODIFIERS, scope, base.expression, calls.text(window)
            ) ?: return null,
            base.cacheable, base.requiresBindings
        )
    }

    /** Keep ordering inside an aggregate separate from WITHIN GROUP ordering. */
    private fun aggregateOrdering(
        start: ModifierExpression,
        chain: SqlCallChain<FirFunctionCall>
    ): ModifierExpression? {
        var result = start
        for (key in listOf(SqlModifier.ORDER, SqlModifier.WITHIN)) {
            val part = chain.parts[key] ?: continue
            val descending = part.callable()?.callableId?.callableName == SelectOrderByDescFunctionName
            result = items(result, key.method, part, descending) ?: return null
        }
        return result
    }

    /**
     * Read OVER statements in declaration order. Only functions owned by the window scope
     * contribute clauses, since an unrelated Kotlin function can share a sorting name.
     */
    private fun windowClauses(start: ModifierExpression, over: FirFunctionCall?): ModifierExpression? {
        if (over == null) return start
        val body = over.lambda()?.body ?: return null
        if (body.hasEmptyWindowPlaceholder()) return start
        var result = start
        for (statement in body.statements) {
            val part = statement.projectionStatementOrNull() as? FirFunctionCall ?: return null
            result = appendWindowClause(result, part) ?: return null
        }
        return result
    }

    /**
     * Kotlin inserts an implicit Unit in an empty `over { }` lambda. It contributes no
     * SQL clause. Explicit Unit, other expressions and mixed blocks still require validation.
     */
    private fun FirBlock.hasEmptyWindowPlaceholder(): Boolean {
        val only = statements.singleOrNull()?.projectionStatementOrNull()
        return only?.source?.kind == KtFakeSourceElementKind.ImplicitUnit.ForEmptyLambda
    }

    /**
     * Map a window method to its runtime clause. Both sorting variants use the same clause
     * and differ only in the default direction applied to unmarked operands.
     */
    private fun appendWindowClause(start: ModifierExpression, part: FirFunctionCall): ModifierExpression? {
        val id = part.callable()?.callableId ?: return null
        if (id.classId != WindowScopeClassId) return null
        val method = id.callableName
        val clause = when {
            method in SelectSortingFunctionNames -> "windowOrder"
            method.asString() == WindowPartitionByFunctionName -> WindowPartitionByFunctionName
            else -> return null
        }
        return items(start, clause, part, method == SelectOrderByDescFunctionName)
    }

    private fun FirFunctionCall.lambda() =
        argumentList.arguments.singleOrNull()?.directLambda()

    /**
     * Flatten varargs in source order and append each operand to the same modifier.
     * An explicit DSL direction overrides the default for that operand alone.
     */
    private fun items(
        start: ModifierExpression,
        clause: String,
        part: FirFunctionCall,
        defaultDescending: Boolean
    ): ModifierExpression? {
        var result = start
        val defaultDirection = if (defaultDescending) SortDescendingFunctionName else SortAscendingFunctionName
        val args = part.argumentList.arguments.flatMap {
            if (it is FirVarargArgumentsExpression) it.arguments else listOf(it)
        }
        for (arg in args) {
            result = appendItem(result, clause, arg, defaultDirection) ?: return null
        }
        return result
    }

    /**
     * A direction wraps the actual column, while a bare SQL function is itself an operand.
     * Resolve only column expressions and keep the original argument as the source location.
     */
    private fun appendItem(
        start: ModifierExpression,
        clause: String,
        arg: FirExpression,
        defaultDirection: Name
    ): ModifierExpression? {
        val direction = (arg as? FirFunctionCall)?.orderingDirection()
        val operand = if (direction == null) arg else arg.explicitReceiver ?: return null
        val value = scalar.readOperand(operand)?.takeIf { it.column } ?: return null
        return ModifierExpression(
            calls.emit(
                arg,
                CompiledHelper.MODIFIER_ITEM,
                start.expression,
                calls.text(clause),
                calls.text((direction ?: defaultDirection).asString()),
                value.expression
            ) ?: return null,
            start.cacheable && value.cacheable, start.requiresBindings || value.requiresBindings
        )
    }

    /** Only unwrap asc and desc from the Kronos sorting scopes. */
    private fun FirFunctionCall.orderingDirection(): Name? {
        val id = callable()?.callableId ?: return null
        if (id.classId !in orderingScopes) return null
        return id.callableName.takeIf { it == SortAscendingFunctionName || it == SortDescendingFunctionName }
    }

    /**
     * Move the aggregate FILTER body into a block that returns a single condition collector.
     * All comparisons share that collector so parameter names and bindings remain consistent.
     * A callback that still needs its own receiver or return target cannot be inlined here.
     */
    private fun filter(start: FirExpression, part: FirFunctionCall): FirExpression? {
        val lambda = part.lambda() ?: return null
        val body = lambda.inlineableFilterBody() ?: return null
        val init = aggregateCondition(part) ?: return null
        val local = conditionCollector(init)
        fun scope() = buildPropertyAccessExpression {
            coneTypeOrNull = init.resolvedType
            calleeReference = buildResolvedNamedReference {
                name = local.name
                resolvedSymbol = local.symbol
            }
        }
        val rewritten = rewriteFilter(lambda, body, ::scope) ?: return null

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

    /** Bind FILTER to the aggregate's own scope, independent of the enclosing query predicate. */
    private fun aggregateCondition(part: FirFunctionCall): FirExpression? {
        val receiver = part.dispatchReceiver ?: return null
        return calls.emit(part, CompiledHelper.AGGREGATE_CONDITION, receiver)
    }

    /** Only the terminal return can be discarded when moving the FILTER body out of its lambda. */
    private fun FirAnonymousFunction.inlineableFilterBody(): FirBlock? {
        val block = body ?: return null
        val tail = block.statements.lastOrNull() as? FirReturnExpression
        return block.takeUnless { it.escapes(this, allowReceiver = true, ignoredReturn = tail) }
    }

    /**
     * Create a final local in the callback module with the resolved collector type.
     * All rewritten comparisons reference this one symbol so the initializer runs only once.
     */
    private fun conditionCollector(init: FirExpression) = buildProperty {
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

    /**
     * Record every predicate on each path through the callback. Reject the whole rewrite
     * if any prefix or terminal expression cannot contribute a condition.
     */
    private fun rewriteFilter(
        lambda: FirAnonymousFunction,
        body: FirBlock,
        scope: () -> FirExpression
    ): FirBlock? {
        val local = scalar.withoutProjectionSlots()
        val transformer = FirPredicateTransformer(local, scope, bindCapturedNull = false)
        return FirCallbackFlow(lambda, calls.session.builtinTypes.unitType.coneType, local, true) { expr, prefix ->
            (prefix + expr).map {
                val predicate = transformer.predicate(it) ?: return@FirCallbackFlow null
                calls.emit(it, CompiledHelper.FILTER, scope(), predicate) ?: return@FirCallbackFlow null
            }
        }.rewrite(body)
    }

    private companion object {
        // The generated local holds the aggregate FILTER predicate until the modifier is built.
        val aggregateConditionName = Name.identifier("aggregateCondition")
        val orderingScopes = setOf(WindowScopeClassId, KTableForSelectClassId, KTableForSortClassId)
    }

    private data class ModifierExpression(
        val expression: FirExpression,
        val cacheable: Boolean,
        val requiresBindings: Boolean
    )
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
