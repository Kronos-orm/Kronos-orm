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
import com.kotlinorm.compiler.fir.dsl.condition.logicalPredicate
import com.kotlinorm.compiler.fir.dsl.condition.nullArgument
import com.kotlinorm.compiler.fir.dsl.condition.predicateOperator
import com.kotlinorm.compiler.fir.dsl.compiledCallSiteId
import com.kotlinorm.compiler.fir.dsl.hasRowCondition
import com.kotlinorm.compiler.fir.resolvers.FirPredicateCallResolver
import com.kotlinorm.compiler.fir.resolvers.FirPredicateOperandResolver
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.resolvers.Scalar
import com.kotlinorm.compiler.fir.resolvers.unwrapNamedExpression
import com.kotlinorm.compiler.fir.generators.typeOfExpression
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
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.isBooleanOrNullableBoolean
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Converts the result of a condition callback into a SQL predicate.
 *
 * ```kotlin
 * User().where { (it.age >= minAge).takeIf(enabled) }
 * ```
 *
 * When enabled is true, the callback contributes age >= minAge. A false gate contributes no predicate.
 * The Kotlin gate and the SQL comparison are handled separately.
 *
 * [bindCapturedNull] decides whether a captured null is data. [kotlinEquality] enables Kotlin's
 * nullable equality for a known clause. Reusable callbacks preserve ordinary SQL comparison.
 */
internal class FirPredicateTransformer(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression,
    private val bindCapturedNull: Boolean,
    private val kotlinEquality: Boolean = bindCapturedNull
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
        // Keep the condition last so parameter order matches the original control flow.
        var guard: FirExpression? = null
        for (source in guards) {
            val next = predicate(source) ?: return null
            guard = withGuard(expr, guard, next) ?: return null
        }
        val condition = predicate(expr) ?: return null
        val result = withGuard(expr, guard, condition) ?: return null
        return listOf(calls.emit(expr, CompiledHelper.FILTER, scope(), result) ?: return null)
    }

    /** Never drop an existing guard when the AND helper cannot be resolved. */
    private fun withGuard(expr: FirExpression, guard: FirExpression?, condition: FirExpression): FirExpression? =
        if (guard == null) condition else emit(expr, "AND", guard, condition)

    /**
     * Dispatch resolved syntax while carrying negation to its leaves. This preserves SQL
     * three-valued logic and keeps Kotlin-only branch guards separate from row predicates.
     */
    private fun predicate(expr: FirExpression, negated: Boolean): FirExpression? {
        return when (expr) {
            is FirWrappedExpression -> predicate(expr.expression, negated)
            is FirSmartCastExpression -> predicate(expr.originalExpression, negated)
            else -> resolvedPredicate(expr, negated)
        }
    }

    /** Dispatch on the resolved expression after removing Kotlin's wrappers and smart casts. */
    private fun resolvedPredicate(expr: FirExpression, negated: Boolean): FirExpression? =
        when (expr) {
            // Use scalar lowering to produce COALESCE before testing its Boolean result.
            is FirElvisExpression -> booleanColumn(expr, negated)
            is FirSafeCallExpression -> scalar.safeLetPredicate(expr, negated, scope()) ?: booleanColumn(expr, negated)
            is FirPropertyAccessExpression -> shorthand(expr, negated) ?: booleanColumn(expr, negated)
            is FirWhenExpression -> conditional(expr, negated)
            is FirFunctionCall -> callResolver.resolve(expr, negated)
            else -> comparison(expr, negated)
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
        if (expr is FirBooleanOperatorExpression) return logicalComparison(expr, op, negated)
        // NOT (x = ANY (...)) cannot be folded to x <> ANY (...). Keep the outer NOT.
        if (negated && op.kind in equalityNullChecks && (op.left.isQuantifiedQuery() || op.right.isQuantifiedQuery())) {
            val site = expr.compiledCallSiteId() ?: return null
            val reverse = op.left.isQuantifiedQuery()
            val lhs = operands.resolve(if (reverse) op.right else op.left)?.takeIf { it.column } ?: return null
            return calls.emit(
                expr, CompiledHelper.CACHED_PREDICATE, scope(), calls.text(site), calls.text(op.kind),
                lhs.expression, if (reverse) op.left else op.right, booleanArgument(true)
            )
        }
        // Negate equality once, before either whole-entity expansion or null normalization.
        val effective = if (negated && op.kind in equalityNullChecks) op.copy(kind = inverse.getValue(op.kind)) else op
        val left = op.left
        val right = op.right
        if (left is FirPropertyAccessExpression && right is FirPropertyAccessExpression &&
            isEntityEquality(effective)
        ) return entityEquality(expr, left, right, effective.kind)
        return scalarComparison(expr, effective, negated)
    }

    /** De Morgan's law inverts the operator and passes the negation to both children. */
    private fun logicalComparison(expr: FirExpression, op: Comparison, negated: Boolean): FirExpression? {
        val left = predicate(op.left, negated) ?: return null
        val right = predicate(op.right, negated) ?: return null
        return emit(expr, op.kind, left, right, negated)
    }

    /** Nullable join rows and differently typed operands cannot expand into whole-entity equality. */
    private fun isEntityEquality(op: Comparison): Boolean =
        op.kind in equalityNullChecks && op.left.resolvedType == op.right.resolvedType &&
            op.left.resolvedType.isKPojoLikeType(calls.session) &&
            !scalar.rows.mayBeNull(op.left) && !scalar.rows.mayBeNull(op.right)

    /**
     * SQL identifiers come from the callback row even when the captured entity is on the left.
     * Reject two table symbols or two captured objects instead of comparing either as row data.
     */
    private fun entityEquality(
        expr: FirExpression,
        left: FirPropertyAccessExpression,
        right: FirPropertyAccessExpression,
        kind: String
    ): FirExpression? {
        val leftRow = scalar.rows.contains(left)
        if (leftRow == scalar.rows.contains(right)) return null
        val owner = if (leftRow) left else right
        val other = if (leftRow) right else left
        return calls.emit(expr, CompiledHelper.ENTITY_EQUALITY, scope(), owner, other, calls.text(kind))
    }

    /**
     * Normalize the SQL column to the left. For equality between a field and a SQL function
     * keep the function as the column expression so Core uses its parameter naming rules.
     */
    private fun scalarComparison(expr: FirExpression, op: Comparison, negated: Boolean): FirExpression? {
        val first = operands.resolve(op.left) ?: return null
        val second = operands.resolve(op.right) ?: return null
        return when {
            first.column && second.column && prefersFunction(op) ->
                columnComparison(expr, op, second, first, true, negated)
            first.column -> columnComparison(expr, op, first, second, false, negated)
            second.column -> columnComparison(expr, op, second, first, true, negated)
            else -> kotlinComparison(expr, op, negated)
        }
    }

    private fun prefersFunction(op: Comparison): Boolean =
        op.kind in equalityNullChecks && op.left is FirPropertyAccessExpression && op.right is FirFunctionCall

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
        return if (expr.hasRowCondition(scalar.rows)) rowConditional(expr, negated) else capturedConditional(expr, negated)
    }

    /**
     * Evaluate captured branch guards in Kotlin and bind only the branch that runs.
     * At least one real predicate must supply the condition type for absent branches.
     */
    private fun capturedConditional(expr: FirWhenExpression, negated: Boolean): FirExpression? {
        val arms = mutableListOf<Pair<FirExpression, FirExpression>>()
        var typeSource: FirExpression? = null
        for (branch in expr.branches) {
            val result = branch.result.statements.singleOrNull() as? FirExpression ?: return null
            if (result is FirReturnExpression) return null
            // A bare Boolean in a branch is not an explicit .asSql() condition.
            val sql = if (isBooleanLiteral(result)) {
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
        if (expr.subjectVariable != null) return subjectCondition(expr, negated)
        var fallback: FirExpression = nullArgument()
        // Each earlier test wraps the CASE built from the remaining branches.
        for (branch in expr.branches.asReversed()) {
            if (branch.hasGuard) return null
            val value = branch.result.statements.singleOrNull() as? FirExpression ?: return null
            val then = branchValue(value, negated) ?: return null
            fallback = caseBranch(expr, branch.condition, then, fallback) ?: return null
        }
        return calls.emit(expr, CompiledHelper.RAW_CONDITION, scope(), fallback)
    }

    /** Reuse scalar subject resolution and negate the final CASE without coercing SQL NULL. */
    private fun subjectCondition(expr: FirWhenExpression, negated: Boolean): FirExpression? {
        val value = scalar.read(expr)?.takeIf { it.column }?.expression ?: return null
        val condition = if (negated) {
            calls.emit(expr, CompiledHelper.BINARY, calls.text("EQ"), value, booleanArgument(false)) ?: return null
        } else value
        return calls.emit(expr, CompiledHelper.RAW_CONDITION, scope(), condition)
    }

    private fun isBooleanLiteral(value: FirExpression): Boolean =
        value is FirLiteralExpression && (value.value == null || value.value is Boolean)

    /** In a SQL CASE, Boolean literals are real values and negation preserves unknown. */
    private fun branchValue(value: FirExpression, negated: Boolean): FirExpression? = when {
        value is FirLiteralExpression && value.value == null -> nullArgument()
        value is FirLiteralExpression && value.value is Boolean -> booleanArgument((value.value == true) xor negated)
        else -> predicate(value, negated)
    }

    /**
     * An else branch supplies the default value directly. Other tests must lower to SQL
     * or be captured Boolean values safe to evaluate without reading the placeholder row.
     */
    private fun caseBranch(
        expr: FirWhenExpression,
        condition: FirExpression,
        then: FirExpression,
        fallback: FirExpression
    ): FirExpression? {
        if (condition is FirElseIfTrueCondition) return then
        val test = predicate(condition) ?: condition.takeIf {
            operands.isKotlinValue(it) && it.resolvedType.isBooleanOrNullableBoolean
        } ?: return null
        return calls.emit(expr, CompiledHelper.CASE, test, then, fallback)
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
        if (!negated) scalarComparisonCall(expr, kind, column, value)?.let { return it }
        return emit(expr, kind, column.expression, value.expression, negated)
    }

    /**
     * Emit direct-field comparisons against captured Kotlin scalar values through the AST cache.
     * Runtime values are passed once as an argument to Core, which binds the slot before cache
     * lookup. Calls, nullable literals, collections, subqueries and other shapes retain the
     * general lowering so their existing SQL semantics stay intact.
     */
    private fun scalarComparisonCall(
        expr: FirExpression,
        kind: String,
        column: Scalar,
        value: Scalar
    ): FirExpression? {
        if (kind !in cachedScalarComparisonKinds || value.column || value.expression is FirLiteralExpression ||
            value.expression.isQuantifiedQuery() || value.expression.isQuery() || !operands.isKotlinValue(value.expression)
        ) return null
        val sourceType = value.expression.resolvedType
        if (!sourceType.isSimpleScalarType()) return null
        // Null ordering operands follow each scope's no-value policy, including write safety.
        if (sourceType.isMarkedNullable && kind !in equalityNullChecks) return null
        val expressionCall = column.expression.unwrapNamedExpression() as? FirFunctionCall ?: return null
        val expressionId = expressionCall.callable()?.callableId ?: return null
        val functionName: String?
        val fieldCall = when (val id = expressionId.asSingleFqName()) {
            CompiledHelper.COLUMN.fqName -> {
                functionName = null
                expressionCall
            }
            CompiledHelper.FUNCTION.fqName, CompiledHelper.CACHED_FUNCTION.fqName -> {
                // The cached overload prepends its own call-site argument to the function name.
                val index = if (id == CompiledHelper.CACHED_FUNCTION.fqName) 1 else 0
                val args = expressionCall.argumentList.arguments
                functionName = (args.getOrNull(index) as? FirLiteralExpression)?.value as? String ?: return null
                val values = args.getOrNull(index + 1) as? FirVarargArgumentsExpression ?: return null
                values.arguments.singleOrNull() as? FirFunctionCall ?: return null
            }
            else -> return null
        }
        if (fieldCall.callable()?.callableId?.asSingleFqName() != CompiledHelper.COLUMN.fqName) return null
        val fieldName = fieldCall.argumentList.arguments.getOrNull(1) as? FirLiteralExpression ?: return null
        val name = fieldName.value as? String ?: return null
        val owner = fieldCall.argumentList.arguments.firstOrNull() ?: return null
        val shapeCode = 0x0001_0001L
        val callSiteId = expr.compiledCallSiteId() ?: return null
        val sourceKType = typeOfExpression(calls.session, sourceType) ?: return null
        val operator = calls.predicateOperator(kind) ?: return null
        return calls.emit(
            expr, CompiledHelper.SCALAR_COMPARISON, scope(), calls.text(callSiteId),
            calls.long(shapeCode), operator, owner, calls.text(name), value.expression, sourceKType,
            nullArgument(), functionName?.let(calls::text) ?: nullArgument()
        )
    }

    /** Keep this fast path to non-generic Kotlin scalars whose KType is sufficient for codecs. */
    private fun org.jetbrains.kotlin.fir.types.ConeKotlinType.isSimpleScalarType(): Boolean {
        val classId = (this as? ConeClassLikeType)?.lookupTag?.classId ?: return false
        return classId in simpleScalarTypes
    }

    /**
     * Keep query operators and the optional-value policy of clause callbacks intact. Known
     * clauses use Kotlin's nullable equality after the scope resolves its missing-value policy.
     * A top-level where treats captured null as data and emits an explicit SQL null comparison.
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
        // A captured null is data in a source predicate. Handle it before the scope can apply its no-value policy.
        if (bindCapturedNull && !value.column) {
            // Non-null literals already have a public parameter name and no missing-value branch.
            if (value.expression is FirLiteralExpression && value.expression.value != null) {
                return emit(expr, kind, column.expression, value.expression)
            }
            scalarComparisonCall(expr, kind, column, value)?.let { return it }
            val site = expr.compiledCallSiteId()?.let(calls::text) ?: nullArgument()
            return calls.emit(
                expr, CompiledHelper.FILTER_EQUALITY, scope(), calls.text(kind), column.expression, value.expression, site
            )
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
        return fieldCondition(access, receiver, kind, negated)
    }

    /**
     * A null test needs only a column. Other field shorthands compare against the source
     * entity snapshot, which requires a direct field of a bound row.
     */
    private fun fieldCondition(
        access: FirPropertyAccessExpression,
        receiver: FirExpression,
        kind: String,
        negated: Boolean
    ): FirExpression? {
        val column = operands.resolve(receiver)?.takeIf { it.column } ?: return null
        if (kind == "NULL" || kind == "NOT_NULL") {
            return emit(access, kind, column.expression, nullArgument(), negated)
        }
        val source = sourceValue(access, receiver) ?: return null
        return emit(access, kind, column.expression, source, negated)
    }

    /** Only a direct field of the bound row has a corresponding value on the source entity. */
    private fun sourceValue(access: FirPropertyAccessExpression, receiver: FirExpression): FirExpression? {
        if (receiver !is FirPropertyAccessExpression) return null
        val owner = receiver.explicitReceiver as? FirPropertyAccessExpression ?: return null
        if (!scalar.rows.contains(owner)) return null
        val name = receiver.callable()?.name?.asString() ?: return null
        return calls.emit(access, CompiledHelper.SOURCE_VALUE, scope(), calls.text(name))
    }

    /**
     * Unwrap a chain of row exclusions and verify that every excluded property belongs to
     * the same callback row. Emit the complete exclusion list in one call to Core.
     */
    private fun rowCondition(origin: FirExpression, expr: FirExpression, kind: String, negated: Boolean): FirExpression? {
        val excluded = mutableListOf<FirPropertyAccessExpression>()
        val row = exclusionSource(expr, excluded) ?: return null
        if (!scalar.rows.contains(row)) return null
        // Validate ownership before passing property names to Core.
        val names = excluded.map {
            if ((it.explicitReceiver as? FirPropertyAccessExpression)?.callable() != row.callable()) return null
            it.callable()?.name?.asString() ?: return null
        }
        val op = if (negated) inverse.getValue(kind) else kind
        val exclusions = calls.varargs(CompiledHelper.ROW_CONDITION, names.map(calls::text)) ?: return null
        return calls.emit(origin, CompiledHelper.ROW_CONDITION, scope(), row, calls.text(op), exclusions)
    }

    /**
     * Follow the receivers of a row-minus-field chain to its original property access.
     * Only the DSL minus operator can remove fields from the generated predicate.
     */
    private fun exclusionSource(
        expr: FirExpression,
        excluded: MutableList<FirPropertyAccessExpression>
    ): FirPropertyAccessExpression? {
        var row = expr
        while (row is FirFunctionCall) {
            val id = row.callable()?.callableId ?: return null
            if (id.classId != KTableForConditionClassId || id.callableName != OperatorNameConventions.MINUS) return null
            excluded += row.argumentList.arguments.singleOrNull() as? FirPropertyAccessExpression ?: return null
            row = row.explicitReceiver ?: return null
        }
        return row as? FirPropertyAccessExpression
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
        // Scalar helpers return a function wrapper. JOIN and HAVING need SqlExpr? instead.
        val site = origin.compiledCallSiteId()
        if (site != null && kind in cachedPredicateKinds) {
            if (op == "AND" || op == "OR") return calls.logicalPredicate(origin, site, op, left, right)
            fieldPredicate(origin, site, kind, left, right, negated)?.let { return it }
            return calls.emit(
                origin, CompiledHelper.CACHED_PREDICATE, scope(), calls.text(site),
                calls.text(op ?: kind), left, right, booleanArgument(op == null)
            )
        }
        val helper = if (op == null) CompiledHelper.NEGATIVE_PREDICATE else CompiledHelper.PREDICATE
        return calls.emit(origin, helper, scope(), calls.text(op ?: kind), left, right)
    }

    /**
     * A plain field with a collection or non-null Kotlin scalar has a fixed SQL operand
     * layout. Preserve named parameter conventions for literals and clause callbacks.
     * Subqueries, nullable operands and function columns need their full scope policy.
     */
    private fun fieldPredicate(
        origin: FirExpression, site: String, kind: String, left: FirExpression, right: FirExpression, negated: Boolean
    ): FirExpression? {
        val column = left as? FirFunctionCall ?: return null
        if (column.callable()?.callableId?.asSingleFqName() != CompiledHelper.COLUMN.fqName) return null
        if (kind == "IN" && !right.isQuery()) {
            return calls.emit(origin, CompiledHelper.FIELD_MEMBERSHIP, scope(), calls.text(site), column, right, booleanArgument(negated))
        }
        if (negated || kind !in cachedScalarComparisonKinds || right.resolvedType.isMarkedNullable ||
            !right.resolvedType.isSimpleScalarType() || !operands.isKotlinValue(right)
        ) return null
        val operator = calls.predicateOperator(kind) ?: return null
        return calls.emit(origin, CompiledHelper.FIELD_COMPARISON, scope(), calls.text(site), operator, column, right)
    }

    private companion object {
        val cachedScalarComparisonKinds = setOf("EQ", "NOT_EQ", "LT", "LT_EQ", "GT", "GT_EQ")
        val cachedPredicateKinds = cachedScalarComparisonKinds + setOf(
            "AND", "OR", "NULL", "NOT_NULL", "NULL_SAFE_EQ", "NULL_SAFE_NE", "IN"
        )
        val simpleScalarTypes = setOf(
            StandardClassIds.Boolean,
            StandardClassIds.Byte,
            StandardClassIds.Short,
            StandardClassIds.Int,
            StandardClassIds.Long,
            StandardClassIds.Float,
            StandardClassIds.Double,
            StandardClassIds.Char,
            StandardClassIds.String
        )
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
