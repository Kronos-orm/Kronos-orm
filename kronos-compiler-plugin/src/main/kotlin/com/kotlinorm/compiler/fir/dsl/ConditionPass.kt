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
        if (!first.column && !second.column) return null
        val (column, value) = if (first.column) first to second else second to first
        val kind = when {
            value.expression is FirLiteralExpression && value.expression.value == null -> when (op.kind) {
                "EQ" -> "NULL"
                "NOT_EQ" -> "NOT_NULL"
                else -> return null
            }
            op.kind == "EQ" || op.kind == "NOT_EQ" -> {
                val comparison = op.sqlKind(scalar.rows, predicate = true)
                // Preserve the optional-parameter contract of where. In filter null is data.
                if (kotlinFilter && !value.column) {
                    return calls.emit(expr, "compiledFilterEquality", scope(), calls.text(comparison),
                        column.expression, value.expression)
                }
                comparison
            }
            first.column -> op.kind
            else -> reversed[op.kind] ?: return null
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
        val args = call.argumentList.arguments
        val method = id.callableName.asString()
        val dsl = id.classId == KTableForConditionClassId
        val text = id.packageName.asString() == "kotlin.text"
        if (method == "contains") closedRange(call, false)?.let { return it }
        if (method == "not" && id.classId?.asFqNameString() == "kotlin.Boolean" && receiver is FirFunctionCall) {
            return closedRange(receiver, true)
        }
        if (!dsl && !text) return null
        if (args.size != 1 && !(text && args.size == 2 && (args.last() as? FirLiteralExpression)?.value == false)) return null
        return methodPredicate(call, method, dsl, receiver, args.first())
    }

    private fun methodPredicate(
        call: FirFunctionCall,
        method: String,
        dsl: Boolean,
        receiver: FirExpression,
        argument: FirExpression
    ): FirExpression? {
        val source = scalar.read(receiver) ?: return null
        val value = scalar.read(argument) ?: return null
        if (method == "contains" && dsl && !source.column && value.column) {
            return emit(call, "IN", value.expression, source.expression)
        }
        if (!source.column || value.column) return null
        val kind = when (method) {
            "between" -> if (dsl) "BETWEEN" else return null
            "like" -> if (dsl) "LIKE" else return null
            "regexp" -> if (dsl) "REGEXP" else return null
            "contains" -> "CONTAINS"
            "startsWith" -> "STARTS"
            "endsWith" -> "ENDS"
            else -> return null
        }
        return emit(call, kind, source.expression, value.expression)
    }

    // A progression or an open-ended range may have a different upper bound or step.
    private fun closedRange(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val range = closedRangeReceiver(call) ?: return null
        val start = scalar.read(range.explicitReceiver ?: return null) ?: return null
        val end = scalar.read(range.argumentList.arguments.singleOrNull() ?: return null) ?: return null
        if (start.column || end.column) return null
        val value = scalar.read(call.argumentList.arguments.singleOrNull() ?: return null)?.takeIf { it.column } ?: return null
        return emit(call, if (negated) "NOT_BETWEEN" else "BETWEEN", value.expression, range)
    }

    private fun closedRangeReceiver(call: FirFunctionCall): FirFunctionCall? {
        val contains = call.callable()?.callableId ?: return null
        if (contains.callableName.asString() != "contains") return null
        if (contains.classId != KTableForConditionClassId && contains.packageName.asString() != "kotlin.ranges") return null
        val range = call.explicitReceiver as? FirFunctionCall ?: return null
        val id = range.callable()?.callableId ?: return null
        if (id.callableName.asString() != "rangeTo" || id.packageName.asString() !in setOf("kotlin", "kotlin.ranges")) return null
        return range
    }

    private fun emit(origin: FirExpression, kind: String, left: FirExpression, right: FirExpression) =
        calls.emit(origin, "compiledPredicate", scope(), calls.text(kind), left, right)

    private companion object {
        val shorthandKinds = mapOf(
            "eq" to "EQ", "neq" to "NOT_EQ", "gt" to "GT", "lt" to "LT", "ge" to "GT_EQ", "le" to "LT_EQ",
            "like" to "LIKE", "notLike" to "NOT_LIKE", "contains" to "CONTAINS", "regexp" to "REGEXP",
            "notRegexp" to "NOT_REGEXP", "startsWith" to "STARTS", "endsWith" to "ENDS"
        )
        val reversed = mapOf("EQ" to "EQ", "NOT_EQ" to "NOT_EQ", "LT" to "GT", "GT" to "LT",
            "LT_EQ" to "GT_EQ", "GT_EQ" to "LT_EQ")
    }
}
