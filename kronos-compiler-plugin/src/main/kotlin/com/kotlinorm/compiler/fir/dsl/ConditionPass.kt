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

import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.name.CallableId

/** Keep column ownership, comparison direction and literal null separate from runtime values. */
internal class ConditionPass(
    private val scalar: ScalarPass,
    private val scope: () -> FirExpression,
    private val kotlinFilter: Boolean
) {
    private val calls get() = scalar.calls

    fun predicate(expr: FirExpression): FirExpression? {
        if (expr is FirWrappedExpression) return predicate(expr.expression)
        if (expr is FirPropertyAccessExpression) return shorthand(expr)
        val op = expr.comparison() ?: return (expr as? FirFunctionCall)?.let(::method)
        if (expr is FirBooleanOperatorExpression) {
            return emit(expr, op.kind, predicate(op.left) ?: return null, predicate(op.right) ?: return null)
        }
        return comparisonPredicate(expr, op)
    }

    private fun comparisonPredicate(expr: FirExpression, op: Comparison): FirExpression? {
        val first = scalar.read(op.left) ?: return null
        val second = scalar.read(op.right) ?: return null
        return when {
            first.column -> columnComparison(expr, op, first, second, reverse = false)
            second.column -> columnComparison(expr, op, second, first, reverse = true)
            else -> null
        }
    }

    private fun columnComparison(
        expr: FirExpression,
        op: Comparison,
        column: Scalar,
        value: Scalar,
        reverse: Boolean
    ): FirExpression? {
        if (value.expression is FirLiteralExpression && value.expression.value == null) {
            val kind = equalityNullChecks[op.kind] ?: return null
            return emit(expr, kind, column.expression, value.expression)
        }
        if (op.kind in equalityNullChecks) return equality(expr, op, column, value)
        val kind = (if (reverse) reversed[op.kind] else op.kind) ?: return null
        return emit(expr, kind, column.expression, value.expression)
    }

    private fun equality(expr: FirExpression, op: Comparison, column: Scalar, value: Scalar): FirExpression? {
        val kind = op.sqlKind(scalar.rows, predicate = true)
        // Preserve the optional-parameter contract of where. In filter null is data.
        if (kotlinFilter && !value.column) {
            return calls.emit(expr, "compiledFilterEquality", scope(), calls.text(kind), column.expression, value.expression)
        }
        return emit(expr, kind, column.expression, value.expression)
    }

    private fun shorthand(access: FirPropertyAccessExpression): FirExpression? {
        val id = access.callable()?.callableId ?: return null
        if (id.classId != KTableForConditionClassId) return null
        val kind = shorthandKinds[id.callableName.asString()] ?: return null
        val receiver = access.explicitReceiver as? FirPropertyAccessExpression ?: return null
        val column = scalar.read(receiver)?.takeIf { it.column } ?: return null
        val name = receiver.callable()?.name?.asString() ?: return null
        val source = calls.emit(access, "compiledSourceValue", scope(), calls.text(name)) ?: return null
        return emit(access, kind, column.expression, source)
    }

    private fun method(call: FirFunctionCall): FirExpression? {
        val id = call.callable()?.callableId ?: return null
        val receiver = call.explicitReceiver ?: return null
        val method = id.callableName.asString()
        if (method == "contains") closedRange(call, false)?.let { return it }
        if (id.isBooleanNot() && receiver is FirFunctionCall) {
            return closedRange(receiver, true)
        }
        val argument = methodArgument(id, call.argumentList.arguments) ?: return null
        return methodPredicate(call, id, receiver, argument)
    }

    private fun methodArgument(id: CallableId, args: List<FirExpression>): FirExpression? {
        val text = id.packageName.asString() == "kotlin.text"
        if (id.classId != KTableForConditionClassId && !text) return null
        if (args.size == 1) return args.first()
        // Kotlin text operations also accept an explicit ignoreCase = false.
        if (!text || args.size != 2) return null
        return if ((args.last() as? FirLiteralExpression)?.value == false) args.first() else null
    }

    private fun predicateKind(dsl: Boolean, name: String) = (if (dsl) dslMethods else textMethods)[name]

    private fun methodPredicate(
        call: FirFunctionCall,
        id: CallableId,
        receiver: FirExpression,
        argument: FirExpression
    ): FirExpression? {
        val source = scalar.read(receiver) ?: return null
        val value = scalar.read(argument) ?: return null
        if (source.column == value.column) return null
        val dsl = id.classId == KTableForConditionClassId
        val name = id.callableName.asString()
        if (value.column) {
            if (!dsl || name != "contains") return null
            return emit(call, "IN", value.expression, source.expression)
        }
        val kind = predicateKind(dsl, name) ?: return null
        return emit(call, kind, source.expression, value.expression)
    }

    // A progression or an open-ended range may have a different upper bound or step.
    private fun closedRange(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val range = closedRangeReceiver(call) ?: return null
        if (!hasValueBounds(range)) return null
        val value = scalar.read(call.argumentList.arguments.singleOrNull() ?: return null)?.takeIf { it.column } ?: return null
        return emit(call, if (negated) "NOT_BETWEEN" else "BETWEEN", value.expression, range)
    }

    private fun hasValueBounds(range: FirFunctionCall): Boolean {
        val start = scalar.read(range.explicitReceiver ?: return false) ?: return false
        val end = scalar.read(range.argumentList.arguments.singleOrNull() ?: return false) ?: return false
        return !start.column && !end.column
    }

    private fun isRangeContains(call: FirFunctionCall): Boolean {
        val id = call.callable()?.callableId ?: return false
        return id.callableName.asString() == "contains" &&
            (id.classId == KTableForConditionClassId || id.packageName.asString() == "kotlin.ranges")
    }

    private fun closedRangeReceiver(call: FirFunctionCall): FirFunctionCall? {
        if (!isRangeContains(call)) return null
        val range = call.explicitReceiver as? FirFunctionCall ?: return null
        val id = range.callable()?.callableId ?: return null
        if (id.callableName.asString() != "rangeTo" || id.packageName.asString() !in setOf("kotlin", "kotlin.ranges")) return null
        return range
    }

    private fun emit(origin: FirExpression, kind: String, left: FirExpression, right: FirExpression) =
        calls.emit(origin, "compiledPredicate", scope(), calls.text(kind), left, right)

    private companion object {
        val textMethods = mapOf("contains" to "CONTAINS", "startsWith" to "STARTS", "endsWith" to "ENDS")
        val dslMethods = textMethods + mapOf("between" to "BETWEEN", "like" to "LIKE", "regexp" to "REGEXP")
        val equalityNullChecks = mapOf("EQ" to "NULL", "NOT_EQ" to "NOT_NULL")
        val shorthandKinds = mapOf(
            "eq" to "EQ", "neq" to "NOT_EQ", "gt" to "GT", "lt" to "LT", "ge" to "GT_EQ", "le" to "LT_EQ",
            "like" to "LIKE", "notLike" to "NOT_LIKE", "contains" to "CONTAINS", "regexp" to "REGEXP",
            "notRegexp" to "NOT_REGEXP", "startsWith" to "STARTS", "endsWith" to "ENDS"
        )
        val reversed = mapOf("EQ" to "EQ", "NOT_EQ" to "NOT_EQ", "LT" to "GT", "GT" to "LT",
            "LT_EQ" to "GT_EQ", "GT_EQ" to "LT_EQ")
    }
}
