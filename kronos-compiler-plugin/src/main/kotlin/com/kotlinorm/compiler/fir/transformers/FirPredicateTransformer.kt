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

import com.kotlinorm.compiler.fir.dsl.condition.booleanArgument
import com.kotlinorm.compiler.fir.dsl.condition.conditionBranches
import com.kotlinorm.compiler.fir.dsl.condition.gatedCondition
import com.kotlinorm.compiler.fir.dsl.condition.nullArgument
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.resolvers.FirPredicateCallResolver
import com.kotlinorm.compiler.fir.resolvers.FirPredicateOperandResolver
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.resolvers.Scalar
import com.kotlinorm.compiler.fir.utils.Comparison
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.comparison
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.isQuantifiedQuery
import com.kotlinorm.compiler.fir.utils.isQuery
import com.kotlinorm.compiler.utils.ComparisonProperty
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirElvisExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.isBooleanOrNullableBoolean
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Converts the result of a condition callback into a SQL predicate.
 *
 * ```kotlin
 * User().filter { (it.age >= minAge).takeIf(enabled) }
 * ```
 *
 * When enabled is true, the callback contributes age >= minAge. A false gate contributes no predicate.
 * The Kotlin gate and the SQL comparison are handled separately.
 *
 * [kotlinFilter] decides whether a captured null is data. [kotlinEquality] enables Kotlin's
 * nullable equality for a known clause. Reusable callbacks preserve ordinary SQL comparison.
 */
internal class FirPredicateTransformer(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression,
    private val kotlinFilter: Boolean,
    private val kotlinEquality: Boolean = kotlinFilter
) {
    private val calls get() = scalar.calls
    private val operands = FirPredicateOperandResolver(scalar)
    private val callResolver = FirPredicateCallResolver(scalar, scope, operands, ::predicate, ::emit)

    /** Lower a single predicate, including aggregate filter predicates. */
    fun predicate(expr: FirExpression): FirExpression? = predicate(expr, false)

    /**
     * Combine the enclosing branch guards with the callback result, then record the finished SQL
     * predicate. If one conjunct fails to lower, the caller must leave the whole callback unchanged.
     */
    fun collect(expr: FirExpression, guards: List<FirExpression>): List<FirFunctionCall>? {
        var guard: FirExpression? = null
        // An optional guard can yield null. The condition scope drops only that missing term.
        for (source in guards) {
            val next = predicate(source) ?: return null
            guard = if (guard == null) next else emit(expr, "AND", guard, next) ?: return null
        }
        val condition = predicate(expr) ?: return null
        val result = if (guard == null) condition else emit(expr, "AND", guard, condition) ?: return null
        return listOf(calls.emit(expr, CompiledHelper.FILTER, scope(), result) ?: return null)
    }

    /**
     * Dispatch resolved syntax while carrying negation to its leaves. This preserves SQL
     * three-valued logic and keeps Kotlin-only branch guards separate from row predicates.
     */
    private fun predicate(expr: FirExpression, negated: Boolean): FirExpression? {
        return when (expr) {
            is FirWrappedExpression -> predicate(expr.expression, negated)
            is FirSmartCastExpression -> predicate(expr.originalExpression, negated)
            // Use scalar lowering to produce COALESCE before testing its Boolean result.
            is FirElvisExpression -> booleanColumn(expr, negated)
            is FirSafeCallExpression -> scalar.safeLetPredicate(expr, negated, scope()) ?: booleanColumn(expr, negated)
            is FirPropertyAccessExpression -> shorthand(expr, negated) ?: booleanColumn(expr, negated)
            is FirWhenExpression -> conditional(expr, negated)
            is FirFunctionCall -> callResolver.resolve(expr, negated)
            else -> comparison(expr, negated)
        }
    }

    /** Read a Boolean column as a predicate without evaluating its placeholder value. */
    private fun booleanColumn(expr: FirExpression, negated: Boolean): FirExpression? {
        if (!expr.resolvedType.isBooleanOrNullableBoolean) return null
        val value = operands.resolve(expr)?.takeIf { it.column } ?: return null
        return emit(expr, "EQ", value.expression, booleanArgument(!negated))
    }

    /**
     * Apply De Morgan's law to logical expressions and distinguish row equality from scalar
     * comparisons. Choose the SQL column before normalizing the operand order and direction.
     */
    private fun comparison(expr: FirExpression, negated: Boolean): FirExpression? {
        val op = expr.comparison() ?: return null
        if (expr is FirBooleanOperatorExpression) {
            val left = predicate(op.left, negated) ?: return null
            val right = predicate(op.right, negated) ?: return null
            return emit(expr, op.kind, left, right, negated)
        }
        if (op.kind in equalityNullChecks) {
            val kind = if (negated) inverse.getValue(op.kind) else op.kind
            if (op.left is FirPropertyAccessExpression && op.right is FirPropertyAccessExpression &&
                op.left.resolvedType == op.right.resolvedType && op.left.resolvedType.isKPojoLikeType(calls.session) &&
                !scalar.rows.mayBeNull(op.left) && !scalar.rows.mayBeNull(op.right)
            ) {
                val lhsRow = scalar.rows.contains(op.left)
                val rhsRow = scalar.rows.contains(op.right)
                // A second row symbol denotes another table, never a captured entity value.
                if (lhsRow == rhsRow) return null
                // SQL identifiers always come from the row, even for captured == it.
                val owner = if (lhsRow) op.left else op.right
                val other = if (lhsRow) op.right else op.left
                return calls.emit(expr, CompiledHelper.ENTITY_EQUALITY, scope(), owner, other, calls.text(kind))
            }
        }
        val first = operands.resolve(op.left) ?: return null
        val second = operands.resolve(op.right) ?: return null
        val effective = if (negated && op.kind in equalityNullChecks) op.copy(kind = inverse.getValue(op.kind)) else op
        return when {
            effective.kind in equalityNullChecks && first.column && second.column &&
                op.left is FirPropertyAccessExpression && op.right is FirFunctionCall ->
                columnComparison(expr, effective, second, first, true, negated)
            first.column -> columnComparison(expr, effective, first, second, false, negated)
            second.column -> columnComparison(expr, effective, second, first, true, negated)
            else -> kotlinComparison(expr, op, negated)
        }
    }

    /** Compare captured operands at Kotlin runtime and bind the resulting Boolean. */
    private fun kotlinComparison(expr: FirExpression, op: Comparison, negated: Boolean): FirExpression? {
        if (!operands.isKotlinValue(op.left) || !operands.isKotlinValue(op.right)) return null
        val result = if (negated) gatedCondition(
            expr, expr, booleanArgument(false), unless = false, otherwise = booleanArgument(true)
        ) else expr
        return calls.emit(expr, CompiledHelper.RAW_CONDITION, scope(), result)
    }

    /**
     * Keep captured if/when subjects and tests in Kotlin so only the selected branch binds values.
     * A condition depending on a database row is instead expressed as a SQL CASE.
     */
    private fun conditional(expr: FirWhenExpression, negated: Boolean): FirExpression? {
        if (expr.subjectVariable?.initializer?.referencesRow(scalar.rows) == true ||
            expr.branches.any { it.condition.referencesRow(scalar.rows) }
        ) return rowConditional(expr, negated)
        val arms = mutableListOf<Pair<FirExpression, FirExpression>>()
        var typeSource: FirExpression? = null
        for (branch in expr.branches) {
            val result = branch.result.statements.singleOrNull() as? FirExpression ?: return null
            if (result is FirReturnExpression) return null
            // A bare Boolean in a branch is not an explicit .asSql() condition.
            val sql = if (result is FirLiteralExpression && (result.value == null || result.value is Boolean)) {
                nullArgument()
            } else {
                val value = predicate(result, negated) ?: return null
                typeSource = value
                value
            }
            arms += branch.condition to sql
        }
        if (arms.lastOrNull()?.first !is FirElseIfTrueCondition) {
            arms += buildElseIfTrueCondition {} to nullArgument()
        }
        return conditionBranches(expr, arms, typeSource ?: return null)
    }

    /**
     * Lower a row-dependent conditional without evaluating its tests on the Kotlin placeholder row.
     * Build SQL CASE from the last branch to preserve first-match order. A subjectful when reuses
     * scalar lowering, which resolves FIR's synthetic subject references to the original column.
     */
    private fun rowConditional(expr: FirWhenExpression, negated: Boolean): FirExpression? {
        if (expr.subjectVariable != null) {
            val value = scalar.read(expr)?.takeIf { it.column }?.expression ?: return null
            val condition = if (negated) {
                calls.emit(expr, CompiledHelper.BINARY, calls.text("EQ"), value, booleanArgument(false)) ?: return null
            } else value
            return calls.emit(expr, CompiledHelper.RAW_CONDITION, scope(), condition)
        }
        var fallback: FirExpression = nullArgument()
        for (branch in expr.branches.asReversed()) {
            if (branch.hasGuard) return null
            val value = branch.result.statements.singleOrNull() as? FirExpression ?: return null
            val then = when {
                value is FirLiteralExpression && value.value == null -> nullArgument()
                value is FirLiteralExpression && value.value is Boolean -> booleanArgument((value.value == true) xor negated)
                else -> predicate(value, negated) ?: return null
            }
            fallback = if (branch.condition is FirElseIfTrueCondition) {
                then
            } else {
                val test = predicate(branch.condition) ?: branch.condition.takeIf {
                    operands.isKotlinValue(it) && it.resolvedType.isBooleanOrNullableBoolean
                } ?: return null
                calls.emit(expr, CompiledHelper.CASE, test, then, fallback) ?: return null
            }
        }
        return calls.emit(expr, CompiledHelper.RAW_CONDITION, scope(), fallback)
    }

    /**
     * Translate a literal null to IS NULL before trying ordinary equality. Reverse inequality
     * direction when the normalized SQL column came from the source expression's right operand.
     */
    private fun columnComparison(
        expr: FirExpression,
        op: Comparison,
        column: Scalar,
        value: Scalar,
        reverse: Boolean,
        negated: Boolean
    ): FirExpression? {
        if (value.expression is FirLiteralExpression && value.expression.value == null) {
            // A source null literal denotes an explicit SQL null test in every condition scope.
            val kind = equalityNullChecks[op.kind] ?: return null
            return emit(expr, kind, column.expression, value.expression)
        }
        if (op.kind in equalityNullChecks) return equality(expr, op, column, value)
        val kind = (if (reverse) reversed[op.kind] else op.kind) ?: return null
        return emit(expr, kind, column.expression, value.expression, negated)
    }

    /**
     * Keep query operators and the optional-value policy of clause callbacks intact. Known
     * clauses use Kotlin's nullable equality after the scope resolves its missing-value policy.
     * Filter treats captured null as data and emits an explicit SQL null comparison.
     */
    private fun equality(expr: FirExpression, op: Comparison, column: Scalar, value: Scalar): FirExpression? {
        if (value.expression.isQuantifiedQuery() || value.expression.isQuery()) {
            return emit(expr, op.kind, column.expression, value.expression)
        }
        // The same reusable clause may run in WHERE, HAVING or JOIN. It follows SQL
        // equality and the receiving scope decides whether a missing input adds a predicate.
        // Correlation keys match across query levels using ordinary SQL equality, as in JOIN ON.
        val correlated = scalar.rows.isCorrelatedColumn(op.left) || scalar.rows.isCorrelatedColumn(op.right)
        val kind = if (kotlinEquality && !correlated) op.sqlKind(scalar.rows, predicate = true) else op.kind
        // A captured null is data in filter. Handle it before the scope can apply its no-value policy.
        if (kotlinFilter && !value.column) {
            return calls.emit(expr, CompiledHelper.FILTER_EQUALITY, scope(), calls.text(kind), column.expression, value.expression)
        }
        return emit(expr, kind, column.expression, value.expression)
    }

    /**
     * Resolve zero-argument condition properties by their declared DSL symbol. A whole-row
     * shorthand expands into column predicates. A field shorthand reads its source snapshot value.
     */
    private fun shorthand(access: FirPropertyAccessExpression, negated: Boolean): FirExpression? {
        val id = access.callable()?.callableId ?: return null
        if (id.classId != KTableForConditionClassId) return null
        val kind = shorthandKinds[id.callableName.asString()] ?: return null
        val receiver = access.explicitReceiver ?: return null
        if (kind in equalityNullChecks && receiver.resolvedType.isKPojoLikeType(calls.session)) {
            return rowCondition(access, receiver, kind, negated)
        }
        val column = operands.resolve(receiver)?.takeIf { it.column } ?: return null
        if (kind == "NULL" || kind == "NOT_NULL") {
            return emit(access, kind, column.expression, nullArgument(), negated)
        }
        if (receiver !is FirPropertyAccessExpression) return null
        val owner = receiver.explicitReceiver as? FirPropertyAccessExpression ?: return null
        if (!scalar.rows.contains(owner)) return null
        val name = receiver.callable()?.name?.asString() ?: return null
        val source = calls.emit(access, CompiledHelper.SOURCE_VALUE, scope(), calls.text(name)) ?: return null
        return emit(access, kind, column.expression, source, negated)
    }

    /**
     * Unwrap a chain of row exclusions and verify that every excluded property belongs to
     * the same callback row. Emit the complete exclusion list in one call to Core.
     */
    private fun rowCondition(origin: FirExpression, expr: FirExpression, kind: String, negated: Boolean): FirExpression? {
        var row = expr
        val excluded = mutableListOf<FirPropertyAccessExpression>()
        while (row is FirFunctionCall) {
            val id = row.callable()?.callableId ?: return null
            if (id.classId != KTableForConditionClassId || id.callableName != OperatorNameConventions.MINUS) return null
            excluded += row.argumentList.arguments.singleOrNull() as? FirPropertyAccessExpression ?: return null
            row = row.explicitReceiver ?: return null
        }
        if (row !is FirPropertyAccessExpression || !scalar.rows.contains(row)) return null
        val names = excluded.map {
            if ((it.explicitReceiver as? FirPropertyAccessExpression)?.callable() != row.callable()) return null
            it.callable()?.name?.asString() ?: return null
        }
        val op = if (negated) inverse.getValue(kind) else kind
        val exclusions = calls.varargs(CompiledHelper.ROW_CONDITION, names.map(calls::text)) ?: return null
        return calls.emit(origin, CompiledHelper.ROW_CONDITION, scope(), row, calls.text(op), exclusions)
    }

    /**
     * Send the normalized operator to Core. Operators with an explicit inverse use that inverse.
     * Others carry a negation flag so Core can preserve both parameter names and its empty-value policy.
     */
    private fun emit(
        origin: FirExpression,
        kind: String,
        left: FirExpression,
        right: FirExpression,
        negated: Boolean = false
    ): FirExpression? {
        val op = if (negated) inverse[kind] else kind
        val helper = if (op == null) CompiledHelper.NEGATIVE_PREDICATE else CompiledHelper.PREDICATE
        return calls.emit(origin, helper, scope(), calls.text(op ?: kind), left, right)
    }

    private companion object {
        val inverse = listOf(
            "AND" to "OR", "NULL" to "NOT_NULL", "EQ" to "NOT_EQ",
            "LIKE" to "NOT_LIKE", "REGEXP" to "NOT_REGEXP", "BETWEEN" to "NOT_BETWEEN"
        ).flatMap { (a, b) -> listOf(a to b, b to a) }.toMap()
        val equalityNullChecks = mapOf("EQ" to "NULL", "NOT_EQ" to "NOT_NULL")
        val shorthandKinds = ComparisonProperty.entries.associate { it.spelling to it.sqlOperator } + mapOf(
            "isNull" to "NULL", "notNull" to "NOT_NULL",
            "like" to "LIKE", "notLike" to "NOT_LIKE", "contains" to "CONTAINS", "regexp" to "REGEXP",
            "notRegexp" to "NOT_REGEXP", "startsWith" to "STARTS", "endsWith" to "ENDS"
        )
        val reversed = mapOf("LT" to "GT", "GT" to "LT", "LT_EQ" to "GT_EQ", "GT_EQ" to "LT_EQ")
    }
}
