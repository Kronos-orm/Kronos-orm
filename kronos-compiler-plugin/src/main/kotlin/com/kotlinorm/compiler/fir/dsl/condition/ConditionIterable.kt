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

import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.comparison
import com.kotlinorm.compiler.fir.utils.isBooleanNot
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KTableForConditionClassId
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

/** Bind only the declared element symbol. Captured getters run inside the generated predicate. */
internal class IterableCondition(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression
) {
    private val calls get() = scalar.calls

    /**
     * Match the standard Iterable overload and resolve its single lambda result. Translate the
     * quantifier into its SQL connector and element polarity. Use a compact matcher for direct
     * string comparisons and generate a typed mapper only when element-property paths are needed.
     */
    fun resolve(call: FirFunctionCall, negated: Boolean): FirExpression? {
        val symbol = call.callable() ?: return null
        val id = symbol.callableId ?: return null
        val name = id.callableName.asString()
        if (id.packageName != KotlinStdlib.collections || id.classId != null) return null
        if (name !in setOf("any", "all", "none")) return null
        val ref = symbol.fir.receiverParameter?.typeRef as? FirResolvedTypeRef ?: return null
        val type = ref.coneType as? ConeClassLikeType ?: return null
        if (type.lookupTag.classId != KotlinStdlib.iterable) return null
        val values = call.explicitReceiver ?: return null
        if (values.referencesRow(scalar.rows)) return null
        val argument = call.argumentList.arguments.singleOrNull() as? FirAnonymousFunctionExpression ?: return null
        val function = argument.anonymousFunction
        val parameter = function.valueParameters.singleOrNull()?.symbol ?: return null
        val body = function.body ?: return null
        if (body.statements.size != 1) return null
        val exit = body.statements.single() as? FirReturnExpression
        if (exit != null && exit.target.labeledElement !== function) return null
        val expr = body.lastExpression() as? FirExpression ?: return null
        // none negates each element and joins with AND; outer negation applies De Morgan.
        val invert = negated xor (name == "none")
        val combine = calls.text(if ((name == "any") xor negated) "OR" else "AND")
        val predicate = element(expr, parameter, invert)
        if (predicate != null) return calls.emit(call, CompiledHelper.ITERABLE_CONDITION, scope(), values, combine, predicate)
        val mapper = ConditionElementLambda(argument)
        val sql = mapped(expr, mapper, invert) ?: return null
        return mapper.emit(calls, call, listOf(scope(), values, combine), sql)
    }

    /**
     * Lower a predicate whose operand reads the current collection element. Recursively combine
     * Boolean leaves and copy only the element-dependent property chain into the generated mapper.
     * A captured row expression on the right would be evaluated as Kotlin and is rejected.
     */
    private fun mapped(expr: FirExpression, mapper: ConditionElementLambda, negated: Boolean): FirExpression? {
        if (expr is FirBooleanOperatorExpression) {
            val left = mapped(expr.leftOperand, mapper, negated) ?: return null
            val right = mapped(expr.rightOperand, mapper, negated) ?: return null
            val combine = if ((expr.kind.name == "AND") xor negated) "AND" else "OR"
            return calls.emit(expr, CompiledHelper.PREDICATE, scope(), calls.text(combine), left, right)
        }
        val op = expr.comparison()
        if (op != null) {
            val field = op.left as? FirPropertyAccessExpression ?: return null
            val row = field.explicitReceiver as? FirPropertyAccessExpression ?: return null
            if (!scalar.rows.contains(row) || op.right.referencesRow(scalar.rows)) return null
            val column = scalar.read(field)?.takeIf { it.column } ?: return null
            val value = mapper.capture(op.right) ?: return null
            // Invert equality directly so comparison helpers preserve their null-value policy.
            val equality = op.kind == "EQ" || op.kind == "NOT_EQ"
            val kind = if (equality && negated) {
                if (op.kind == "EQ") "NOT_EQ" else "EQ"
            } else op.kind
            if (kind !in setOf("EQ", "NOT_EQ", "GT", "GT_EQ", "LT", "LT_EQ")) return null
            if (value is FirLiteralExpression && value.value == null) return null
            val helper = if (negated && !equality) CompiledHelper.NEGATIVE_PREDICATE else CompiledHelper.PREDICATE
            return calls.emit(expr, helper, scope(), calls.text(kind), column.expression, value)
        }
        val call = expr as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        val receiver = call.explicitReceiver ?: return null
        if (id.isBooleanNot()) return mapped(receiver, mapper, !negated)
        val dsl = id.classId == KTableForConditionClassId
        if (!dsl && id.packageName != KotlinStdlib.text) return null
        val arg = call.argumentList.arguments.singleOrNull() ?: return null
        if (arg.referencesRow(scalar.rows) || receiver !is FirPropertyAccessExpression) return null
        val column = scalar.read(receiver)?.takeIf { it.column } ?: return null
        val kind = matchKind(id.callableName.asString(), dsl) ?: return null
        val negateFlag = negated && kind != "LIKE" && kind != "REGEXP"
        val helper = if (negateFlag) CompiledHelper.NEGATIVE_PREDICATE else CompiledHelper.PREDICATE
        val matcher = if (negated && !negateFlag) "NOT_$kind" else kind
        return calls.emit(expr, helper, scope(), calls.text(matcher), column.expression, mapper.capture(arg) ?: return null)
    }

    /**
     * Build a reusable runtime matcher for string predicates such as tags.any { row.name.contains(it) }.
     * Match the exact lambda parameter symbol and a column belonging to the callback row before
     * constructing either a leaf matcher or a group of matchers.
     */
    private fun element(expr: FirExpression, parameter: FirValueParameterSymbol, negated: Boolean): FirExpression? {
        if (expr is FirBooleanOperatorExpression) {
            val left = element(expr.leftOperand, parameter, negated) ?: return null
            val right = element(expr.rightOperand, parameter, negated) ?: return null
            val combine = if ((expr.kind.name == "AND") xor negated) "AND" else "OR"
            return calls.emit(expr, CompiledHelper.ELEMENT_GROUP, scope(), calls.text(combine), left, right)
        }
        val call = expr as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        val receiver = call.explicitReceiver ?: return null
        if (id.isBooleanNot()) return element(receiver, parameter, !negated)
        val dsl = id.classId == KTableForConditionClassId
        if (!dsl && id.packageName != KotlinStdlib.text) return null
        val args = call.argumentList.arguments
        if (args.size != 1 && (dsl || args.size != 2 || (args.last() as? FirLiteralExpression)?.value != false)) return null
        if ((args.first() as? FirPropertyAccessExpression)?.callable() != parameter) return null
        val field = receiver as? FirPropertyAccessExpression ?: return null
        val row = field.explicitReceiver as? FirPropertyAccessExpression ?: return null
        if (!scalar.rows.contains(row)) return null
        val column = scalar.read(field)?.takeIf { it.column } ?: return null
        val kind = matchKind(id.callableName.asString(), dsl) ?: return null
        return calls.emit(expr, CompiledHelper.ELEMENT_MATCH, scope(), column.expression, calls.text(if (negated) "NOT_$kind" else kind))
    }

    private fun matchKind(name: String, dsl: Boolean): String? = when (name) {
        "contains" -> "CONTAINS"
        "startsWith" -> "STARTS"
        "endsWith" -> "ENDS"
        "like" -> if (dsl) "LIKE" else null
        "regexp" -> if (dsl) "REGEXP" else null
        else -> null
    }
}
