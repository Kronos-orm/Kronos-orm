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

@file:OptIn(UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.dsl.compiledCallSiteId
import com.kotlinorm.compiler.fir.dsl.function.CompiledColumn
import com.kotlinorm.compiler.fir.dsl.function.columnArguments
import com.kotlinorm.compiler.fir.dsl.function.columnHelper
import com.kotlinorm.compiler.fir.dsl.function.compiledFunctionArguments
import com.kotlinorm.compiler.fir.generators.typeOfExpression
import com.kotlinorm.compiler.fir.resolvers.FirPredicateOperandResolver
import com.kotlinorm.compiler.fir.resolvers.Scalar
import com.kotlinorm.compiler.fir.resolvers.unwrapNamedExpression
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.isQuantifiedQuery
import com.kotlinorm.compiler.fir.utils.isQuery
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Choose the Core recorder once the transformer has identified the SQL operands.
 * For example, `it.id > cursor` can use one typed slot, whereas `it.id in ids`
 * needs membership expansion and the current scope's empty-collection policy.
 */
internal class FirPredicateEmitter(
    private val calls: FirRuntimeCalls,
    private val operands: FirPredicateOperandResolver,
    private val scope: () -> FirExpression
) {
    /**
     * Emit direct-field comparisons against captured Kotlin scalar values through the AST cache.
     * Runtime values are passed once as an argument to Core, which binds the slot before cache
     * lookup. Calls, nullable literals, collections, subqueries and other shapes retain the
     * general lowering so their existing SQL semantics stay intact.
     */
    fun scalarComparisonCall(
        expr: FirExpression,
        kind: String,
        column: Scalar,
        value: Scalar
    ): FirExpression? {
        if (!isSlotCandidate(kind, value)) return null
        val sourceType = value.expression.resolvedType
        if (!sourceType.isSimpleScalarType()) return null
        // Null ordering operands follow each scope's no-value policy, including write safety.
        if (sourceType.isMarkedNullable && kind !in equalityNullChecks) return null
        val operand = comparisonColumn(column.expression) ?: return null
        return emitScalarComparison(expr, kind, operand, value.expression)
    }

    /** Keep literals on their named-parameter path and queries in their own binding scope. */
    private fun isSlotCandidate(kind: String, value: Scalar): Boolean {
        if (kind !in cachedScalarComparisonKinds || value.column) return false
        val input = value.expression
        if (input is FirLiteralExpression || input.isQuantifiedQuery() || input.isQuery()) return false
        return operands.isKotlinValue(input)
    }

    /** A slot carries the Kotlin source type for Codec resolution and the original comparison site. */
    private fun emitScalarComparison(
        expr: FirExpression,
        kind: String,
        operand: ComparisonColumn,
        value: FirExpression
    ): FirExpression? {
        val shapeCode = 0x0001_0001L
        val callSiteId = expr.compiledCallSiteId() ?: return null
        val sourceKType = sourceType(value) ?: return null
        val operator = calls.predicateOperator(kind) ?: return null
        if (operand.functionName == null) {
            calls.emit(
                expr, CompiledHelper.COLUMN_COMPARISON, scope(), calls.text(callSiteId), operator,
                operand.column.owner, calls.text(operand.column.name), value, sourceKType
            )?.let { return it }
        }
        return calls.emit(
            expr, CompiledHelper.SCALAR_COMPARISON, scope(), calls.text(callSiteId),
            calls.long(shapeCode), operator, operand.column.owner, calls.text(operand.column.name), value, sourceKType,
            nullArgument(), operand.functionName?.let(calls::text) ?: nullArgument()
        )
    }

    /** Only exact built-ins share a descriptor. In particular Int? must stay nullable for Codec dispatch. */
    private fun sourceType(value: FirExpression): FirExpression? {
        val type = value.resolvedType
        val helper = if (type.isMarkedNullable) null else when ((type as? ConeClassLikeType)?.lookupTag?.classId) {
            StandardClassIds.Int -> CompiledHelper.INT_SOURCE
            StandardClassIds.Long -> CompiledHelper.LONG_SOURCE
            StandardClassIds.String -> CompiledHelper.STRING_SOURCE
            StandardClassIds.Boolean -> CompiledHelper.BOOLEAN_SOURCE
            else -> null
        }
        return helper?.let { calls.emit(value, it) } ?: typeOfExpression(calls.session, type)
    }

    /**
     * Fuse only the final recording call. In a range the left child must finish
     * binding before the upper bound is evaluated, including when a getter throws.
     * A named comparison already has a Field argument before the captured value.
     */
    fun filter(origin: FirExpression, predicate: FirExpression): FirFunctionCall? {
        val call = predicate as? FirFunctionCall
        if (call != null) {
            val args = call.argumentList.arguments
            val direct = when (call.callable()?.callableId?.asSingleFqName()) {
                CompiledHelper.COLUMN_COMPARISON.fqName ->
                    calls.emit(origin, CompiledHelper.COLUMN_FILTER, *args.toTypedArray())
                CompiledHelper.FIELD_COMPARISON.fqName ->
                    calls.emit(origin, CompiledHelper.FIELD_FILTER, *args.toTypedArray())
                CompiledHelper.LOGICAL_PREDICATE.fqName ->
                    calls.columnPairFilter(origin, args)
                        ?: calls.emit(origin, CompiledHelper.LOGICAL_FILTER, scope(), *args.toTypedArray())
                else -> null
            }
            if (direct != null) return direct
        }
        return calls.emit(origin, CompiledHelper.FILTER, scope(), predicate)
    }

    private class ComparisonColumn(val column: CompiledColumn, val functionName: String?)

    /**
     * Both user.id == id and length(user.name) > min have a single physical source.
     * Only unwrap the compiler's constant name and direct column operand. A calculated
     * argument, nested function or custom call must keep its original lowering.
     */
    private fun comparisonColumn(expression: FirExpression): ComparisonColumn? {
        val call = expression.unwrapNamedExpression() as? FirFunctionCall ?: return null
        val direct = call.columnHelper()
        if (direct != null) return direct.columnArguments()?.let { ComparisonColumn(it, null) }
        val function = call.compiledFunctionArguments() ?: return null
        val name = (function.name as? FirLiteralExpression)?.value as? String ?: return null
        val column = function.singleColumn()?.columnArguments() ?: return null
        return ComparisonColumn(column, name)
    }

    /** Keep this fast path to non-generic Kotlin scalars whose KType is sufficient for codecs. */
    private fun ConeKotlinType.isSimpleScalarType(): Boolean {
        val classId = (this as? ConeClassLikeType)?.lookupTag?.classId ?: return false
        return classId in simpleScalarTypes
    }

    /**
     * Send the normalized operator to Core. Operators with an explicit inverse use that inverse.
     * Others carry a negation flag so Core can preserve both parameter names and its empty-value policy.
     */
    fun emit(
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
            return cachedPredicate(origin, site, kind, op, left, right, negated)
        }
        val helper = if (op == null) CompiledHelper.NEGATIVE_PREDICATE else CompiledHelper.PREDICATE
        return calls.emit(origin, helper, scope(), calls.text(op ?: kind), left, right)
    }

    /**
     * Logical operators use the normalized inverse. Membership and other field helpers
     * need the original kind and negation flag to preserve dynamic condition semantics.
     */
    private fun cachedPredicate(
        origin: FirExpression, site: String, kind: String, op: String?,
        left: FirExpression, right: FirExpression, negated: Boolean
    ): FirExpression? {
        if (op == "AND" || op == "OR") return calls.logicalPredicate(origin, site, op, left, right)
        fieldPredicate(origin, site, kind, left, right, negated)?.let { return it }
        return calls.emit(
            origin, CompiledHelper.CACHED_PREDICATE, scope(), calls.text(site),
            calls.text(op ?: kind), left, right, booleanArgument(op == null)
        )
    }

    /**
     * A plain field with a collection or non-null Kotlin scalar has a fixed SQL operand
     * layout. Preserve named parameter conventions for literals and clause callbacks.
     * Subqueries, nullable operands and function columns need their full scope policy.
     */
    private fun fieldPredicate(
        origin: FirExpression, site: String, kind: String, left: FirExpression, right: FirExpression, negated: Boolean
    ): FirExpression? {
        val column = left.columnHelper() ?: return null
        if (kind == "IN" && !right.isQuery()) {
            return calls.emit(origin, CompiledHelper.FIELD_MEMBERSHIP, scope(), calls.text(site), column, right, booleanArgument(negated))
        }
        if (!canBindNamedScalar(kind, right, negated)) return null
        val operator = calls.predicateOperator(kind) ?: return null
        return calls.emit(origin, CompiledHelper.FIELD_COMPARISON, scope(), calls.text(site), operator, column, right)
    }

    /** Negation changes the operator and null can change SQL shape. Both require the general binder. */
    private fun canBindNamedScalar(kind: String, value: FirExpression, negated: Boolean): Boolean =
        !negated && kind in cachedScalarComparisonKinds && !value.resolvedType.isMarkedNullable &&
            value.resolvedType.isSimpleScalarType() && operands.isKotlinValue(value)

    companion object {
        private val cachedScalarComparisonKinds = setOf("EQ", "NOT_EQ", "LT", "LT_EQ", "GT", "GT_EQ")
        private val cachedPredicateKinds = cachedScalarComparisonKinds + setOf(
            "AND", "OR", "NULL", "NOT_NULL", "NULL_SAFE_EQ", "NULL_SAFE_NE", "IN"
        )
        private val simpleScalarTypes = setOf(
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
    }
}
