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

import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.callbackCandidates
import com.kotlinorm.compiler.fir.utils.receiverClassId
import com.kotlinorm.compiler.fir.utils.directLambda
import com.kotlinorm.compiler.fir.utils.hasCompiledDslBody
import com.kotlinorm.compiler.fir.utils.installDslBody
import com.kotlinorm.compiler.fir.utils.isDslBracketSelector
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildCatch
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildTryExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildUnitExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenBranch
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenExpression
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.fir.types.isBooleanOrNullableBoolean
import org.jetbrains.kotlin.fir.types.isNothing
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.fir.types.isUnit
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.types.ConstantValueKind


/** Copy only the control flow that carries a selector. Leave the source tree intact for diagnostics. */
internal class FirCallbackFlow(
    private val lambda: FirAnonymousFunction,
    private val returnType: ConeKotlinType,
    private val scalar: FirScalarExpressionResolver,
    private val condition: Boolean,
    private val preserveDeclaredBooleanResult: Boolean = false,
    private val emitEmptyCondition: ((FirLiteralExpression) -> FirFunctionCall?)? = null,
    private val emit: (FirExpression, List<FirExpression>) -> List<FirFunctionCall>?
) {
    private val returns = mutableSetOf<FirReturnExpression>()
    private var collected = false
    private val selectorScopes = mutableListOf<FirAnonymousFunction>()

    private val nonLocalPaths = mutableSetOf<FirElement>()

    /**
     * Discover every return targeting the original callback before rewriting its result paths.
     * A nested inline lambda may own one of those returns. Stage the new bodies for both the
     * outer callback and its nested owners, then install them only when every return was resolved.
     */
    fun rewrite(body: FirBlock): FirBlock? {
        val owners = mutableSetOf<FirAnonymousFunction>()
        val path = mutableListOf<FirElement>()
        body.accept(object : FirDefaultVisitorVoid() {
            /** Record the ancestor path of each nested return so unrelated nested code stays intact. */
            override fun visitElement(element: FirElement) {
                if (element is FirReturnExpression && element.target.labeledElement === lambda) {
                    returns += element
                    val scope = path.lastOrNull { it is FirAnonymousFunctionExpression }
                    if (scope is FirAnonymousFunctionExpression) {
                        owners += scope.anonymousFunction
                        nonLocalPaths.addAll(path)
                        nonLocalPaths += element
                    }
                }
                path += element
                element.acceptChildren(this)
                path.removeAt(path.lastIndex)
            }
        })
        // A non-local return can be inside an inline scope whose ordinary result
        // has a different type. Stage all changes until every exit is accounted for.
        val updates = owners.associateWith { owner ->
            if (owner.hasCompiledDslBody) return null
            block(owner.body ?: return null, selector = false, nested = true) ?: return null
        }
        val result = block(body, true) ?: return null
        if (!collected || returns.isNotEmpty()) return null
        updates.forEach { (owner, replacement) -> owner.installDslBody(replacement) }
        return result
    }

    /**
     * Walk statements in source order. A callback result and any return targeting the callback
     * are SQL result positions. Preserve intervening Kotlin statements and emit queued Boolean
     * predicates before the next statement can change their captured values.
     */
    private fun block(original: FirBlock, selector: Boolean, nested: Boolean = false): FirBlock? {
        if (nested && original !in nonLocalPaths) return original
        val output = mutableListOf<FirStatement>()
        val pending = mutableListOf<FirExpression>()
        // Flush before intervening Kotlin statements. addCondition combines successive groups with AND.
        fun flush(): Boolean {
            if (pending.isEmpty()) return true
            output.addAll(emit(pending.last(), pending.dropLast(1)) ?: return false)
            pending.clear()
            collected = true
            return true
        }
        original.statements.forEachIndexed { index, statement ->
            val tail = selector && index == original.statements.lastIndex
            val exit = statement as? FirReturnExpression
            val raw = exit?.result ?: statement as? FirExpression
            val outerReturn = exit?.target?.labeledElement === lambda
            val resultPath = tail || outerReturn
            val delegated = if (resultPath && raw is FirFunctionCall) raw.selectorScope() else null
            val value = delegated?.body ?: raw
            if (exit != null && outerReturn) returns.remove(exit)
            if (nested && !outerReturn && statement !in nonLocalPaths) {
                output += statement
                return@forEachIndexed
            }
            if (!nested && exit != null && !outerReturn) return null
            // Emit a single compiledFilter around simple predicate branches. This keeps
            // the subject temporary inside the when expression, including on backends
            // that do not retain anonymous-function FIR metadata.
            val predicateBranch = if (condition && resultPath && value is FirWhenExpression &&
                value.branches.all { arm -> arm.result.statements.singleOrNull() !is FirReturnExpression }
            ) emit(value, pending.toList()) else null
            val branch = when (value) {
                is FirWhenExpression -> predicateBranch == null && value.isKotlinBranch()
                is FirBlock, is FirTryExpression -> true
                else -> false
            }
            if (!resultPath && !branch) {
                if (nested || statement in nonLocalPaths && value is FirFunctionCall &&
                    value.coneTypeOrNull?.isBooleanOrNullableBoolean != true
                ) {
                    if (!flush()) return null
                    output += statement
                } else if (condition && value != null && value.coneTypeOrNull?.isBooleanOrNullableBoolean == true) {
                    pending += value
                } else {
                    if (!flush()) return null
                    // Calls such as check(with(this) { row.id == current }) consume actual
                    // Kotlin values. This statement is not one of the callback's SQL predicates.
                    output += statement
                }
                return@forEachIndexed
            }
            if (value == null) return null
            // The DSL indexing overload can return Unit. Give the collector the source call
            // before treating Unit as an ordinary Kotlin statement.
            val unitResult = if (!condition && resultPath && !branch && value.isDslBracketSelector() && value.coneTypeOrNull?.isUnit == true) {
                emit(value, emptyList())?.takeIf { it.isNotEmpty() }
            } else null
            val result = when {
                resultPath && value is FirFunctionCall && value.retainsKotlinResult() -> {
                    if (!flush()) return null
                    value
                }
                branch -> {
                    if (!flush()) return null
                    control(value, resultPath, nested && !outerReturn, delegated) ?: return null
                }
                condition && resultPath && value is FirLiteralExpression && value.value == null -> {
                    if (!flush()) return null
                    // A mutation can distinguish an intentional empty predicate from a callback
                    // that was never lowered. Preserve the original null as its Kotlin result.
                    emitEmptyCondition?.let { collectEmpty ->
                        output += collectEmpty(value) ?: return null
                        collected = true
                    }
                    value
                }
                unitResult == null && (value.coneTypeOrNull?.isNothing == true || value.coneTypeOrNull?.isUnit == true) -> {
                    if (value.coneTypeOrNull?.isUnit == true && value.referencesRow(scalar.rows)) return null
                    if (!flush()) return null
                    value
                }
                else -> {
                    val calls = unitResult ?: predicateBranch
                        ?: emit(value, pending.toList())?.takeIf { it.isNotEmpty() }
                        ?: return null
                    pending.clear()
                    collected = true
                    if (returnType.isUnit) {
                        output.addAll(calls)
                        buildUnitExpression { source = value.source }
                    } else if (condition && preserveDeclaredBooleanResult && returnType.isBooleanOrNullableBoolean) {
                        // Reusable ToFilter callbacks can also run as Kotlin functions.
                        // Preserve their neutral false result after recording the predicate.
                        output.addAll(calls)
                        buildLiteralExpression(value.source, ConstantValueKind.Boolean, false, setType = true)
                    } else {
                        val type = calls.last().coneTypeOrNull ?: return null
                        if (type.isSubtypeOf(returnType, scalar.calls.session)) {
                            output.addAll(calls.dropLast(1))
                            calls.last()
                        } else {
                            // The collector result has type Any?. A typed callback can still
                            // return an unused JVM primitive or a nullable reference result.
                            output.addAll(calls)
                            neutralResult(value) ?: return null
                        }
                    }
                }
            }
            if (delegated != null && result.usesScopeReceiver(delegated.lambda)) return null
            output += if (exit == null) result else buildReturnExpression {
                source = exit.source
                target = exit.target
                this.result = result
            }
        }
        if (!flush()) return null
        return buildBlock {
            source = original.source
            coneTypeOrNull = original.resultType(selector)
            statements.addAll(output)
        }
    }

    /**
     * Expose the result of Kotlin run or with when its body uses the current DSL scope.
     * Reject early jumps to the inner lambda before lifting its body. After SQL lowering,
     * check for any remaining use of the inner receiver. DSL member calls naturally lose
     * that receiver when they become recorder calls on the outer callback.
     */
    private fun FirFunctionCall.selectorScope(): SelectorScope? {
        val id = callable()?.callableId ?: return null
        val args = argumentList.arguments
        val owner = when (id) {
            KotlinStdlib.runFunction -> extensionReceiver
            KotlinStdlib.withFunction -> args.firstOrNull() ?: return null
            else -> return null
        }
        if (owner != null) {
            // Each lifted extension scope aliases the original DSL receiver.
            val symbol = (owner as? FirThisReceiverExpression)?.calleeReference?.boundSymbol ?: return null
            if (symbol != lambda.receiverParameter?.symbol &&
                selectorScopes.none { it.receiverParameter?.symbol == symbol }
            ) return null
        }
        val inner = args.lastOrNull()?.directLambda() ?: return null
        val body = inner.body ?: return null
        val last = body.statements.lastOrNull() ?: return null
        val result = if (last is FirReturnExpression && last.target.labeledElement === inner) last.result else last
        // A return targeting a deeper lambda stays valid when that lambda moves with the block.
        var dependent = false
        body.accept(object : FirDefaultVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (element is FirReturnExpression && element !== last && element.target.labeledElement === inner) {
                    dependent = true
                }
                if (!dependent) element.acceptChildren(this)
            }
        })
        if (dependent) return null
        return SelectorScope(inner, buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            statements.addAll(body.statements.dropLast(1))
            statements += result
        })
    }

    private data class SelectorScope(val lambda: FirAnonymousFunction, val body: FirBlock)

    /** Confirm the lowered block can run outside the scope lambda that originally owned it. */
    private fun FirExpression.usesScopeReceiver(owner: FirAnonymousFunction): Boolean {
        val symbol = owner.receiverParameter?.symbol ?: return false
        var used = false
        accept(object : FirDefaultVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (element is FirThisReceiverExpression && element.calleeReference.boundSymbol == symbol) used = true
                if (!used) element.acceptChildren(this)
            }
        })
        return used
    }

    /**
     * Keep an apply/also that returns this DSL receiver, and preserve a call to a known
     * DSL callback that already records into the same scope. Recording its return as
     * another INSERT value or projection would collect twice.
     */
    private fun FirFunctionCall.retainsKotlinResult(): Boolean {
        val id = callable()?.callableId ?: return false
        val receiver = (explicitReceiver ?: extensionReceiver ?: dispatchReceiver)
        val scope = lambda.receiverParameter?.symbol
        fun FirExpression?.isScope() = this is FirThisReceiverExpression && calleeReference.boundSymbol == scope
        return when (id) {
            KotlinStdlib.applyFunction, KotlinStdlib.alsoFunction -> receiver.isScope()
            ProjectionSymbols.invokeRowCallback -> {
                val delegates = receiver?.callbackCandidates().orEmpty()
                delegates.isNotEmpty() && delegates.all {
                    it.lambda.receiverClassId() == lambda.receiverClassId()
                } && argumentList.arguments.firstOrNull().isScope()
            }
            else -> false
        }
    }

    /**
     * Preserve a typed callback's calling convention after collecting its SQL operands.
     * The DSL consumes the recorded operands. Nullable results and reference returns
     * use null, while non-null primitives need a zero value for their backend return type.
     */
    private fun neutralResult(origin: FirExpression): FirExpression? {
        val type = returnType as? ConeClassLikeType ?: return null
        val (kind, value) = if (type.isMarkedNullable) {
            ConstantValueKind.Null to null
        } else when (type.lookupTag.classId) {
            StandardClassIds.Boolean -> ConstantValueKind.Boolean to false
            StandardClassIds.Byte -> ConstantValueKind.Byte to 0.toByte()
            StandardClassIds.Short -> ConstantValueKind.Short to 0.toShort()
            StandardClassIds.Int -> ConstantValueKind.Int to 0
            StandardClassIds.Long -> ConstantValueKind.Long to 0L
            StandardClassIds.Char -> ConstantValueKind.Char to '\u0000'
            StandardClassIds.Float -> ConstantValueKind.Float to 0f
            StandardClassIds.Double -> ConstantValueKind.Double to 0.0
            else -> ConstantValueKind.Null to null
        }
        return buildLiteralExpression(origin.source, kind, value, setType = true).apply {
            // Order/type checking here was performed against the user's original callback.
            replaceConeTypeOrNull(type)
        }
    }

    private fun FirExpression.resultType(selector: Boolean) =
        if (selector && coneTypeOrNull?.isNothing != true) returnType else coneTypeOrNull

    // Row-dependent tests belong to SQL CASE. Only captured Kotlin values choose a runtime branch.
    private fun FirWhenExpression.isKotlinBranch(): Boolean =
        subjectVariable?.initializer?.referencesRow(scalar.rows) != true &&
            branches.none { it.condition.referencesRow(scalar.rows) }

    /** Keep a lifted receiver visible while resolving a nested selector in the same scope. */
    private fun control(
        value: FirExpression, selector: Boolean, nested: Boolean, scope: SelectorScope?
    ): FirExpression? {
        if (scope == null) return control(value, selector, nested)
        selectorScopes += scope.lambda
        return try {
            control(value, selector, nested)
        } finally {
            selectorScopes.removeAt(selectorScopes.lastIndex)
        }
    }

    /**
     * Rebuild a branch or try expression with the same subject, catch parameters and cleanup.
     * Only result paths can collect SQL. Finally blocks retain their Kotlin cleanup behavior.
     */
    private fun control(value: FirExpression, selector: Boolean, nested: Boolean): FirExpression? = when (value) {
        is FirBlock -> block(value, selector, nested)
        is FirWhenExpression -> buildWhenExpression {
            source = value.source
            coneTypeOrNull = value.resultType(selector)
            calleeReference = value.calleeReference
            usedAsExpression = value.usedAsExpression
            exhaustivenessStatus = value.exhaustivenessStatus
            subjectVariable = value.subjectVariable
            value.branches.forEach { arm ->
                branches += buildWhenBranch(arm.hasGuard) {
                    source = arm.source
                    condition = arm.condition
                    result = block(arm.result, selector, nested) ?: return null
                }
            }
        }
        is FirTryExpression -> buildTryExpression {
            source = value.source
            coneTypeOrNull = value.resultType(selector)
            calleeReference = value.calleeReference
            tryBlock = block(value.tryBlock, selector, nested) ?: return null
            value.catches.forEach { arm ->
                catches += buildCatch {
                    source = arm.source
                    parameter = arm.parameter
                    block = this@FirCallbackFlow.block(arm.block, selector, nested) ?: return null
                }
            }
            finallyBlock = value.finallyBlock?.let { block(it, selector = false, nested = true) ?: return null }
        }
        else -> null
    }
}
