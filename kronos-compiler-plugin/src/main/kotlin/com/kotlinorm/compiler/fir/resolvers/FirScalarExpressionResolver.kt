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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.dsl.RowBindings
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.utils.Comparison
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.closedRangeReceiver
import com.kotlinorm.compiler.fir.utils.comparison
import com.kotlinorm.compiler.fir.utils.isBooleanNot
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirElvisExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenBranch
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenSubjectExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.resolvedType

/**
 * Resolves a single SQL value while preserving the difference between a column and a captured value.
 *
 * ```kotlin
 * User().select { [(it.username ?: "guest").alias("display")] }
 * ```
 *
 * Scalar-call representation of the Elvis expression
 *
 * ```kotlin
 * compiledBinary("COALESCE", compiledColumn(it, "username"), "guest")
 * ```
 *
 * The projection transformer records the alias on the result of this operand. This resolver also reports
 * whether an operand contains a column so callers can identify values that can be evaluated in Kotlin.
 */
internal class FirScalarExpressionResolver(
    val calls: FirRuntimeCalls,
    val rows: RowBindings,
    private val insertSelect: Boolean
) {
    private val functions = FirSqlFunctionResolver(this)

    /**
     * Interpret a Kotlin expression as a SQL operand. A result can contain an emitted SQL call or a
     * Kotlin value to bind at runtime. Null means this expression shape cannot be resolved here.
     * The optional subject is already resolved so a subject-based when can reuse the same SQL operand.
     */
    fun read(expr: FirExpression, subject: Scalar? = null): Scalar? {
        return when (expr) {
            is FirSmartCastExpression -> read(expr.originalExpression, subject)
            is FirWrappedExpression -> read(expr.expression, subject)
            is FirWhenSubjectExpression -> subject
            is FirLiteralExpression -> Scalar(expr, false)
            is FirPropertyAccessExpression -> property(expr)
            else -> operation(expr, subject)
        }
    }

    /** Resolve native FIR syntax first and then look up any recognized function by its callable symbol. */
    private fun operation(expr: FirExpression, subject: Scalar?): Scalar? = when (expr) {
        is FirElvisExpression -> binary(expr, Comparison("COALESCE", expr.lhs, expr.rhs), subject)
        is FirSafeCallExpression -> safeCall(expr)
        is FirWhenExpression -> conditional(expr)
        else -> {
            val result = expr.comparison()?.let { binary(expr, it, subject) }
            if (result == null && expr is FirFunctionCall) {
                rangeTest(expr, subject) ?: functions.resolve(expr)
            } else result
        }
    }

    /**
     * Resolve both `if (row.age in 18..65)` and `when (row.age) { !in 18..65 -> ... }`.
     * A subject reference is meaningful only in its enclosing when. Keep the tested value
     * as one SQL operand so a computed column is not repeated in two comparisons.
     */
    private fun rangeTest(expr: FirFunctionCall, subject: Scalar?): Scalar? {
        val negated = expr.callable()?.callableId?.isBooleanNot() == true
        val membership = if (negated) expr.explicitReceiver as? FirFunctionCall ?: return null else expr
        val range = membership.closedRangeReceiver() ?: return null
        val operand = membership.argumentList.arguments.singleOrNull() ?: return null
        // Leave ordinary Kotlin membership to the caller. Only row-dependent tests become SQL.
        val value = read(operand, subject)?.takeIf { it.column } ?: return null
        return range.emitBetween(expr, value, negated)
    }

    /** Resolve each bound independently so a column can supply either inclusive endpoint. */
    private fun FirFunctionCall.emitBetween(origin: FirExpression, value: Scalar, negated: Boolean): Scalar? {
        val start = read(explicitReceiver ?: return null) ?: return null
        val end = read(argumentList.arguments.singleOrNull() ?: return null) ?: return null
        val kind = calls.text(if (negated) "NOT_BETWEEN" else "BETWEEN")
        val test = calls.emit(origin, CompiledHelper.BETWEEN, kind, value.expression, start.expression, end.expression)
        return test?.let { Scalar(it, true) }
    }

    /**
     * Translate supported safe calls on a SQL column while keeping the result nullable. Standard
     * let comparisons use a separate helper because a null receiver skips the lambda entirely.
     * A recognized string or SQL function can otherwise consume the resolved nullable receiver.
     */
    private fun safeCall(expr: FirSafeCallExpression): Scalar? {
        val receiver = read(expr.receiver)?.takeIf { it.column } ?: return null
        val selector = expr.selector as? FirQualifiedAccessExpression ?: return null
        if (selector is FirFunctionCall && selector.isStandardLet()) {
            val (kind, other) = letComparison(selector, false) ?: return null
            val value = calls.emit(expr, CompiledHelper.LET_COMPARISON, calls.text(kind), receiver.expression, other)
            return value?.let { Scalar(it, true) }
        }
        return functions.kotlin(selector, receiver)
    }

    private fun FirFunctionCall.isStandardLet() = callable()?.callableId == KotlinStdlib.letFunction

    /** Record a standard let comparison in a filter while preserving the safe call's null result. */
    fun safeLetPredicate(expr: FirSafeCallExpression, negated: Boolean, scope: FirExpression): FirExpression? {
        val call = expr.selector as? FirFunctionCall ?: return null
        if (!call.isStandardLet()) return null
        val receiver = read(expr.receiver)?.takeIf { it.column } ?: return null
        val (kind, other) = letComparison(call, negated) ?: return null
        return calls.emit(expr, CompiledHelper.LET_PREDICATE, scope, calls.text(kind), receiver.expression, other)
    }

    /**
     * Extract the single comparison from a standard let body. Resolve the lambda parameter by
     * symbol so a nested receiver or shadowed parameter cannot escape into the outer query.
     * A longer body may contain local declarations or effects and cannot be moved.
     */
    private fun letComparison(call: FirFunctionCall, negated: Boolean): Pair<String, FirExpression>? {
        val argument = call.argumentList.arguments.singleOrNull()?.projectionStatementOrNull()
            as? FirAnonymousFunctionExpression ?: return null
        val lambda = argument.anonymousFunction
        val body = lambda.body ?: return null
        if (body.statements.size != 1) return null
        val result = body.lastExpression() as? FirExpression ?: return null
        val parameter = lambda.valueParameters.singleOrNull()?.symbol ?: return null
        return letOperand(result.comparison() ?: return null, parameter, negated)
    }

    /**
     * Move the let parameter to the receiver side of an equality or inequality. Only literals
     * and property accesses that can be resolved outside the lambda are valid opposite operands.
     * Keep the comparison's polarity when the outer filter negates it.
     */
    private fun letOperand(op: Comparison, parameter: FirValueParameterSymbol, negated: Boolean): Pair<String, FirExpression>? {
        if (op.kind != "EQ" && op.kind != "NOT_EQ") return null
        // Equality and inequality are symmetric, so the parameter can appear on either side.
        val value = when (parameter) {
            (op.left as? FirPropertyAccessExpression)?.callable() -> op.right
            (op.right as? FirPropertyAccessExpression)?.callable() -> op.left
            else -> return null
        }
        val other = letComparisonValue(value, parameter) ?: return null
        val equal = (op.kind == "EQ") != negated
        return (if (equal) "EQ" else "NOT_EQ") to other
    }

    /** The opposite operand survives outside let, so it cannot be the lambda parameter itself. */
    private fun letComparisonValue(value: FirExpression, parameter: FirValueParameterSymbol): FirExpression? =
        when (value) {
            is FirLiteralExpression -> value
            is FirPropertyAccessExpression -> if (value.callable() == parameter) null else read(value)?.expression
            else -> null
        }

    /** Translate the standard String.length property's receiver before resolving entity columns. */
    private fun property(expr: FirPropertyAccessExpression): Scalar? {
        val owner = expr.explicitReceiver ?: return Scalar(expr, false)
        if (expr.callable()?.callableId == KotlinStdlib.stringLength) {
            return functions.kotlin(expr, read(owner) ?: return null)
        }
        return column(expr, owner)
    }

    /** Generated projections use their output name when the INSERT SELECT planner rebuilds a branch. */
    fun columnReader(owner: FirExpression): CompiledHelper {
        val type = owner.resolvedType as? ConeClassLikeType
        return if (insertSelect && type?.lookupTag?.classId?.packageFqName == GeneratedProjectionPackageFqName) {
            // A generated projection exposes output aliases, which may differ from source columns.
            CompiledHelper.INSERT_OUTPUT
        } else CompiledHelper.COLUMN
    }

    /**
     * Resolve the owning row and the property symbol before building a column read. INSERT SELECT
     * also accepts a qualified source entity such as other.code in an arithmetic expression.
     * Conflict updates preserve the distinction between the current target and the incoming row.
     */
    private fun column(expr: FirPropertyAccessExpression, owner: FirExpression): Scalar? {
        if (!isColumnOwner(owner)) return null
        val name = (expr.callable() as? FirPropertySymbol)?.name?.asString() ?: return null
        val reader = when {
            !rows.isConflict -> columnReader(owner)
            rows.ownsTarget(expr) -> CompiledHelper.CURRENT
            else -> CompiledHelper.INCOMING
        }
        return Scalar(calls.emit(expr, reader, owner, calls.text(name)) ?: return null, true)
    }

    /** INSERT SELECT can capture another entity, but evaluating a nested row getter would lose SQL identity. */
    private fun isColumnOwner(owner: FirExpression): Boolean {
        val bound = owner is FirPropertyAccessExpression && rows.contains(owner)
        if (!bound && (!insertSelect || owner.referencesRow(rows))) return false
        return owner.resolvedType.isKPojoLikeType(calls.session)
    }

    /** Emit SQL for column-dependent binary operations. A captured left Elvis operand keeps Kotlin evaluation. */
    private fun binary(expr: FirExpression, op: Comparison, subject: Scalar?): Scalar? {
        val left = read(op.left, subject) ?: return null
        val right = read(op.right, subject) ?: return null
        if (!left.column && (!right.column || op.kind == "COALESCE")) return null
        return Scalar(calls.emit(expr, CompiledHelper.BINARY, calls.text(op.sqlKind(rows, predicate = false)), left.expression, right.expression)
            ?: return null, true)
    }

    /**
     * Lower a Kotlin if or when to CASE by resolving the default and building each preceding branch
     * against it. A subject-based when shares one resolved column operand across its comparisons.
     * Every non-default branch needs a SQL condition and a resolvable result.
     */
    private fun conditional(expr: FirWhenExpression): Scalar? {
        val subject = expr.subjectVariable?.initializer?.let { read(it) ?: return null }
        var fallback: FirExpression? = null
        // Each branch needs the expression for the remaining alternatives.
        for (branch in expr.branches.asReversed()) {
            fallback = caseBranch(expr, branch, subject, fallback) ?: return null
        }
        return Scalar(fallback ?: return null, true)
    }

    /**
     * Add one CASE branch when it has a single result and no guard. A guard or a multi-statement
     * body can have Kotlin evaluation rules this SQL representation cannot preserve.
     * The else branch supplies the default value used by all preceding branches.
     */
    private fun caseBranch(
        expr: FirWhenExpression,
        branch: FirWhenBranch,
        subject: Scalar?,
        fallback: FirExpression?
    ): FirExpression? {
        if (branch.hasGuard || branch.result.statements.size != 1) return null
        val result = branch.result.lastExpression() as? FirExpression ?: return null
        val value = read(result)?.expression ?: return null
        if (branch.condition is FirElseIfTrueCondition) return value
        val test = read(branch.condition, subject)?.takeIf { it.column } ?: return null
        return calls.emit(expr, CompiledHelper.CASE, test.expression, value, fallback ?: return null)
    }
}

/** Whether the operand depends on a SQL column determines which branches can stay in Kotlin. */
internal data class Scalar(val expression: FirExpression, val column: Boolean)
