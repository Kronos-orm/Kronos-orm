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

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.dsl.compiledCallSiteId
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.utils.Comparison
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.comparison
import com.kotlinorm.compiler.fir.utils.isBooleanNot
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef

/**
 * Translate `tags.any { row.name.contains(it) }` and `ranges.all { row.age >= it.min }`.
 * Only a resolved Iterable quantifier over captured values can expand to a SQL predicate.
 */
internal class IterableCondition(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression
) {
    private val calls get() = scalar.calls

    /**
     * Prefer a reusable element matcher when every leaf compares the lambda parameter
     * directly. If a leaf needs property access, rebuild the whole tree with one typed
     * mapper so all element getters run against the same runtime argument.
     */
    fun resolve(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val name = call.iterableQuantifier() ?: return null
        val values = call.explicitReceiver ?: return null
        if (values.referencesRow(scalar.rows)) return null
        return expand(call, values, name, negated)
    }

    /**
     * Combine each element using the quantifier's connector and polarity. For example,
     * none { p } expands to NOT p(a) AND NOT p(b) for two elements. Both the direct
     * matcher and the typed mapper must use the same rule.
     */
    private fun expand(call: FirFunctionCall, values: FirExpression, name: String, negated: Boolean): FirExpression? {
        val argument = call.argumentList.arguments.singleOrNull() as? FirAnonymousFunctionExpression ?: return null
        val parameter = argument.anonymousFunction.valueParameters.singleOrNull()?.symbol ?: return null
        val expr = argument.predicateResult() ?: return null

        // none negates each element and joins with AND. Outer negation applies De Morgan.
        val invert = negated xor (name == "none")
        val combine = calls.text(connector(name == "any", negated))
        val predicate = predicateTree(expr, invert, CompiledHelper.ELEMENT_GROUP) { leaf, negative ->
            element(leaf, parameter, negative)
        }
        if (predicate != null) {
            return calls.emit(call, CompiledHelper.ITERABLE_CONDITION, scope(), values, combine, predicate)
        }

        // Build the mapper only after the direct matcher has declined the complete tree.
        val mapper = ConditionElementLambda(argument)
        val sql = predicateTree(expr, invert, CompiledHelper.PREDICATE) { leaf, negative ->
            mapped(leaf, mapper, negative)
        } ?: return null
        return mapper.emit(calls, call, listOf(scope(), values, combine), sql)
    }

    /** Negating a group swaps its connector as well as negating the individual operands. */
    private fun connector(disjunction: Boolean, negated: Boolean) =
        if (disjunction xor negated) "OR" else "AND"

    /** Exclude same-named user functions, array overloads and members of unrelated classes. */
    private fun FirFunctionCall.iterableQuantifier(): String? {
        val symbol = callable() ?: return null
        val id = symbol.callableId ?: return null
        if (id.packageName != KotlinStdlib.collections || id.classId != null) return null
        if (!isIterableReceiver(symbol.fir.receiverParameter?.typeRef as? FirResolvedTypeRef)) return null
        return id.callableName.asString().takeIf { it in quantifiers }
    }

    /** Collection extension overloads for arrays have different SQL binding semantics. */
    private fun isIterableReceiver(ref: FirResolvedTypeRef?): Boolean =
        (ref?.coneType as? ConeClassLikeType)?.lookupTag?.classId == KotlinStdlib.iterable

    /** Replacing a multi-statement callback or a non-local return would lose Kotlin control flow. */
    private fun FirAnonymousFunctionExpression.predicateResult(): FirExpression? {
        val body = anonymousFunction.body ?: return null
        val statement = body.statements.singleOrNull() ?: return null
        if (statement is FirReturnExpression && statement.target.labeledElement !== anonymousFunction) return null
        return body.lastExpression() as? FirExpression
    }

    /**
     * Share Boolean traversal between direct matchers and mapped predicates. Propagate
     * negation to each leaf while reversing AND/OR. A missing child invalidates the
     * entire group, since dropping a predicate would change which rows are selected.
     */
    private fun predicateTree(
        expr: FirExpression,
        negated: Boolean,
        group: CompiledHelper,
        leaf: (FirExpression, Boolean) -> FirExpression?
    ): FirExpression? {
        if (expr is FirBooleanOperatorExpression) {
            val left = predicateTree(expr.leftOperand, negated, group, leaf) ?: return null
            val right = predicateTree(expr.rightOperand, negated, group, leaf) ?: return null
            val combine = connector(expr.kind.name != "AND", negated)
            // Direct matchers are Kotlin functions. Only mapped SQL children can be cached.
            if (group == CompiledHelper.PREDICATE) {
                expr.compiledCallSiteId()?.let { site ->
                    return calls.logicalPredicate(expr, site, combine, left, right)
                }
            }
            return calls.emit(expr, group, scope(), calls.text(combine), left, right)
        }
        // Only Kotlin Boolean.not is transparent. A user-defined not remains a leaf.
        if (expr is FirFunctionCall && expr.callable()?.callableId?.isBooleanNot() == true) {
            val receiver = expr.explicitReceiver ?: return null
            return predicateTree(receiver, !negated, group, leaf)
        }
        return leaf(expr, negated)
    }

    /**
     * Map a single comparison or string matcher. Reject a captured SQL row on the
     * right because that operand would execute as Kotlin inside the generated mapper.
     */
    private fun mapped(expr: FirExpression, mapper: ConditionElementLambda, negated: Boolean): FirExpression? {
        val comparison = expr.comparison()
        if (comparison != null) return mappedComparison(expr, comparison, mapper, negated)
        val match = expr.stringMatch() ?: return null
        return mappedMatch(expr, match, mapper, negated)
    }

    /**
     * Bind the argument inside the generated mapper, once per collection element.
     * Keep the SQL column outside the capture so a query property is never read
     * from the placeholder entity at runtime.
     */
    private fun mappedMatch(
        expr: FirExpression,
        match: StringMatch,
        mapper: ConditionElementLambda,
        negated: Boolean
    ): FirExpression? {
        val argument = match.arguments.singleOrNull() ?: return null
        if (argument.referencesRow(scalar.rows)) return null
        val column = scalar.read(match.field)?.takeIf { it.column } ?: return null
        val value = mapper.capture(argument) ?: return null

        // LIKE and REGEXP have explicit negative operators. Text helpers use a polarity flag.
        val helper = predicateHelper(negated && !match.hasNegativeOperator)
        val matcher = match.mappedKind(negated)
        return calls.emit(expr, helper, scope(), calls.text(matcher), column.expression, value)
    }

    /**
     * Resolve the left column on the query row and bind the right operand to the
     * collection element. Keep equality inversion explicit for Core's null policy.
     */
    private fun mappedComparison(
        expr: FirExpression,
        comparison: Comparison,
        mapper: ConditionElementLambda,
        negated: Boolean
    ): FirExpression? {
        val column = rowColumn(comparison.left) ?: return null
        val value = mapper.captureComparisonValue(comparison.right) ?: return null

        // Negating an ordered comparison uses the negative predicate runtime helper.
        val kind = comparison.predicateKind(negated) ?: return null
        val invert = negated && kind !in equalityOperators
        val site = expr.compiledCallSiteId()
        if (site == null) return calls.emit(expr, predicateHelper(invert), scope(), calls.text(kind), column, value)
        return calls.emit(
            expr, CompiledHelper.CACHED_PREDICATE, scope(), calls.text(site),
            calls.text(kind), column, value, booleanArgument(invert)
        )
    }

    /** Reject row-dependent operands before capture, and leave null literals to the ordinary null policy. */
    private fun ConditionElementLambda.captureComparisonValue(operand: FirExpression): FirExpression? {
        if (operand.referencesRow(scalar.rows)) return null
        val value = capture(operand) ?: return null
        return value.takeUnless { it is FirLiteralExpression && it.value == null }
    }

    /** Reject unsupported comparison operators rather than converting them to equality. */
    private fun Comparison.predicateKind(negated: Boolean): String? =
        when (kind) {
            "EQ" -> if (negated) "NOT_EQ" else "EQ"
            "NOT_EQ" -> if (negated) "EQ" else "NOT_EQ"
            "GT", "GT_EQ", "LT", "LT_EQ" -> kind
            else -> null
        }

    /** Invert the emitted predicate only if the operator itself has not already been inverted. */
    private fun predicateHelper(negate: Boolean) =
        if (negate) CompiledHelper.NEGATIVE_PREDICATE else CompiledHelper.PREDICATE

    /** Require the exact lambda parameter, not an unrelated captured value with the same name. */
    private fun element(expr: FirExpression, parameter: FirValueParameterSymbol, negated: Boolean): FirExpression? {
        val match = expr.stringMatch() ?: return null
        val argument = match.directArgument() ?: return null
        if (argument.callable() != parameter) return null
        val column = rowColumn(match.field) ?: return null
        val kind = if (negated) "NOT_${match.kind}" else match.kind
        return calls.emit(expr, CompiledHelper.ELEMENT_MATCH, scope(), column, calls.text(kind))
    }

    /** A direct column must belong to a registered SQL row rather than the collection element. */
    private fun rowColumn(expr: FirExpression): FirExpression? {
        val field = expr as? FirPropertyAccessExpression ?: return null
        val row = field.explicitReceiver as? FirPropertyAccessExpression ?: return null
        if (!scalar.rows.contains(row)) return null
        return scalar.read(field)?.takeIf { it.column }?.expression
    }

    /** Match only supported Kotlin text functions and condition DSL operators. */
    private fun FirExpression.stringMatch(): StringMatch? {
        val call = this as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        val dsl = id.classId == KTableForConditionClassId
        if (!dsl && id.packageName != KotlinStdlib.text) return null
        val field = call.explicitReceiver as? FirPropertyAccessExpression ?: return null
        val kind = matchKind(id.callableName.asString(), dsl) ?: return null
        return StringMatch(field, kind, call.argumentList.arguments, dsl)
    }

    private data class StringMatch(
        val field: FirPropertyAccessExpression,
        val kind: String,
        val arguments: List<FirExpression>,
        val dsl: Boolean
    ) {
        val hasNegativeOperator get() = kind == "LIKE" || kind == "REGEXP"

        /** Only DSL operators carry their negation in the SQL operation name. */
        fun mappedKind(negated: Boolean) = if (negated && hasNegativeOperator) "NOT_$kind" else kind

        /** Standard string matchers can spell out the default ignoreCase = false. */
        fun directArgument(): FirPropertyAccessExpression? {
            if (arguments.size == 1) return arguments.first() as? FirPropertyAccessExpression
            if (dsl || arguments.size != 2) return null
            if ((arguments.last() as? FirLiteralExpression)?.value != false) return null
            return arguments.first() as? FirPropertyAccessExpression
        }
    }

    private fun matchKind(name: String, dsl: Boolean): String? = when (name) {
        "contains" -> "CONTAINS"
        "startsWith" -> "STARTS"
        "endsWith" -> "ENDS"
        "like" -> if (dsl) "LIKE" else null
        "regexp" -> if (dsl) "REGEXP" else null
        else -> null
    }

    private companion object {
        val equalityOperators = setOf("EQ", "NOT_EQ")
        val quantifiers = setOf("any", "all", "none")
    }
}
