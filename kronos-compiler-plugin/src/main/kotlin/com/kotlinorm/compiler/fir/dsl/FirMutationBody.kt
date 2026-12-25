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

import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.hasCompiledDslBody
import com.kotlinorm.compiler.fir.utils.scopeFunctionBinding
import com.kotlinorm.compiler.utils.KTableForSetClassId
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.fir.visitors.FirTransformer
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Collect all eligible assignments before changing any statement. Preserve the original FIR control
 * flow and do not install a partially rewritten callback if one of its statements is unsupported.
 */
internal class FirMutationBody(
    private val rows: RowBindings,
    private val sqlOnly: Boolean,
    private val assignment: (FirVariableAssignment, Boolean) -> FirStatement?,
    private val increment: (FirFunctionCall, MutationIncrement, Boolean) -> FirFunctionCall?
) : FirDefaultVisitorVoid() {
    /**
     * Copy the root block while keeping the resolved child nodes and their lexical bindings.
     *
     * During collection the visitor reads the child blocks. A complete plan is required before
     * their statements can change, so an unsupported write leaves the original callback intact.
     */
    fun rewrite(body: FirBlock): FirBlock? {
        val rewritten = buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            annotations.addAll(body.annotations)
            statements.addAll(body.statements)
        }
        rewritten.replaceIsUnitCoerced(body.isUnitCoerced)
        rewritten.accept(this)
        return rewritten.takeIf { commit() }
    }

    private val updates = mutableMapOf<FirStatement, FirStatement>()
    private val blocks = mutableSetOf<FirBlock>()
    private val aliases = mutableSetOf<FirBasedSymbol<*>>()
    private val localVariables = mutableSetOf<FirBasedSymbol<*>>()
    private var valid = true

    override fun visitProperty(property: FirProperty) {
        if (property.isLocal && property.delegate == null) {
            if (property.isVar) localVariables += property.symbol
            else if (!sqlOnly && isTargetRow(property.initializer)) aliases += property.symbol
        }
        visitElement(property)
    }

    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        if (!sqlOnly) bindScopeFunction(functionCall)
        visitElement(functionCall)
    }

    private fun bindScopeFunction(call: FirFunctionCall) {
        val binding = call.scopeFunctionBinding() ?: return
        if (isTargetRow(binding.receiver)) aliases += binding.alias
    }

    private fun isTargetRow(access: FirExpression?): Boolean = when (access) {
        is FirPropertyAccessExpression -> rows.contains(access) || access.callable()?.let(aliases::contains) == true
        is FirThisReceiverExpression -> (access.calleeReference.boundSymbol as? FirBasedSymbol<*>)
        ?.let(aliases::contains) == true
        else -> false
    }

    override fun visitElement(element: FirElement) {
        if (valid) element.acceptChildren(this)
    }

    override fun visitAnonymousFunctionExpression(anonymousFunctionExpression: FirAnonymousFunctionExpression) {
        val lambda = anonymousFunctionExpression.anonymousFunction
        if (!lambda.hasCompiledDslBody) lambda.body?.accept(this)
    }

    override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
        // SQL rows have no Kotlin value for control flow. Only the scalar resolver may
        // consume their fields (including CASE expressions on assignment RHSs).
        if (sqlOnly && rows.contains(propertyAccessExpression)) valid = false
        visitElement(propertyAccessExpression)
    }

    /**
     * Plan the writes owned by this callback and visit the Kotlin statements around them.
     *
     * The statement being replaced can sit inside an explicit return. Preserve that return's
     * target and install the recorder in its result position. In SQL-only mode, a rejected write
     * invalidates the entire plan because applying the other writes would change the SQL effect.
     */
    override fun visitBlock(block: FirBlock) {
        for (original in block.statements) {
            if (!valid) return
            val statement = (original as? FirReturnExpression)?.result ?: original
            val updated = planWrite(statement)
            // A rejected write invalidates the callback. Unchanged statements still need a visit.
            when {
                updated == null -> valid = false
                updated === statement -> original.accept(this)
                else -> {
                    if (!sqlOnly) statement.acceptChildren(this)
                    updates[original] = preserveReturn(original, updated)
                    blocks += block
                }
            }
        }
    }

    /** Return the original node for ordinary Kotlin code, a recorder for writes, or null to reject. */
    private fun planWrite(statement: FirStatement): FirStatement? = when (statement) {
        is FirVariableAssignment -> planAssignment(statement)
        is FirFunctionCall -> planIncrement(statement)
        else -> statement
    }

    /** A SQL-only callback can assign to local variables but never to a captured or incoming row. */
    private fun planAssignment(statement: FirVariableAssignment): FirStatement? {
        if (owns(statement.lValue)) return assignment(statement, sqlOnly)
        val target = (statement.lValue as? FirPropertyAccessExpression)?.callable()
        return statement.takeIf { !sqlOnly || target?.let(localVariables::contains) == true }
    }

    /** Reject unowned DSL increments in SQL-only callbacks so a placeholder cannot discard a write. */
    private fun planIncrement(statement: FirFunctionCall): FirStatement? {
        val operation = statement.mutationIncrementOrNull() ?: return statement
        if (ownsIncrement(statement)) return increment(statement, operation, sqlOnly)
        return statement.takeUnless { sqlOnly }
    }

    /** A recorder replacing a returned expression must still exit the same labeled callback. */
    private fun preserveReturn(original: FirStatement, updated: FirStatement): FirStatement {
        if (original !is FirReturnExpression || updated !is FirExpression) return updated
        return buildReturnExpression {
            source = original.source
            target = original.target
            result = updated
        }
    }

    private fun ownsIncrement(statement: FirFunctionCall): Boolean {
        val receiver = statement.explicitReceiver
        if (receiver is FirCallableReferenceAccess) return !sqlOnly && isTargetRow(receiver.explicitReceiver)
        return owns(receiver)
    }

    private fun owns(target: FirExpression?): Boolean =
        target is FirPropertyAccessExpression && (rows.ownsTarget(target) ||
            (!sqlOnly && isTargetRow(target.explicitReceiver ?: target.dispatchReceiver)))

    /**
     * Apply the complete list of replacements to the existing blocks.
     *
     * Visit statements in the recorded blocks only. Inner functions have their own analysis and
     * unrelated declarations keep their resolved children, return targets and symbol identities.
     */
    private fun commit(): Boolean {
        if (!valid || updates.isEmpty()) return false
        val transformer = object : FirTransformer<Unit>() {
            override fun <E : FirElement> transformElement(element: E, data: Unit): E = element

            override fun transformVariableAssignment(variableAssignment: FirVariableAssignment, data: Unit) =
                updates[variableAssignment] ?: variableAssignment

            override fun transformFunctionCall(functionCall: FirFunctionCall, data: Unit) =
                updates[functionCall] ?: functionCall

            override fun transformReturnExpression(returnExpression: FirReturnExpression, data: Unit) =
                updates[returnExpression] ?: returnExpression
        }
        blocks.forEach { it.transformStatements(transformer, Unit) }
        return true
    }
}

/** SQL function and parameter direction for the two operators declared by the SET receiver. */
internal enum class MutationIncrement(val sign: String, val sqlFunction: String) {
    ADD("+", "add"),
    SUBTRACT("-", "sub")
}

/** Match the declaration so application operators with the same names keep their own semantics. */
private fun FirFunctionCall.mutationIncrementOrNull(): MutationIncrement? {
    val id = callable()?.callableId ?: return null
    if (id.classId != KTableForSetClassId) return null
    return when (id.callableName) {
        OperatorNameConventions.PLUS_ASSIGN -> MutationIncrement.ADD
        OperatorNameConventions.MINUS_ASSIGN -> MutationIncrement.SUBTRACT
        else -> null
    }
}
