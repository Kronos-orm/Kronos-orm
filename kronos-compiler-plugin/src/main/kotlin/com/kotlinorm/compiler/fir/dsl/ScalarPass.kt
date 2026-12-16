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

import com.kotlinorm.compiler.fir.lastExpression
import com.kotlinorm.compiler.fir.isKPojoLikeType
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRules
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.*
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal fun FirQualifiedAccessExpression.callable() =
    (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirCallableSymbol<*>

internal data class Scalar(val expression: FirExpression, val column: Boolean)

internal data class Comparison(val kind: String, val left: FirExpression, val right: FirExpression)

internal fun FirExpression.comparison(): Comparison? = when (this) {
    is FirComparisonExpression -> compareToCall.explicitReceiver?.let {
        Comparison(operation.name, it, compareToCall.argumentList.arguments.single())
    }
    is FirEqualityOperatorCall -> if (operation.name in setOf("EQ", "NOT_EQ")) {
        Comparison(operation.name, argumentList.arguments.first(), argumentList.arguments.last())
    } else null
    is FirBooleanOperatorExpression -> Comparison(kind.name, leftOperand, rightOperand)
    else -> null
}

/** SQL control flow is driven by a column. Captured Kotlin values retain their own evaluation rules. */
internal class ScalarPass(val calls: FirRuntimeCalls, val lambda: FirAnonymousFunction) {
    fun read(expr: FirExpression, subject: Scalar? = null): Scalar? {
        return when (expr) {
            is FirSmartCastExpression -> read(expr.originalExpression, subject)
            is FirWrappedExpression -> read(expr.expression, subject)
            is FirWhenSubjectExpression -> subject
            is FirLiteralExpression -> Scalar(expr, false)
            is FirPropertyAccessExpression -> property(expr)
            is FirElvisExpression -> binary(expr, Comparison("COALESCE", expr.lhs, expr.rhs), subject)
            is FirSafeCallExpression -> {
                val receiver = read(expr.receiver)?.takeIf { it.column } ?: return null
                val selector = expr.selector as? FirQualifiedAccessExpression ?: return null
                if (selector is FirFunctionCall && selector.argumentList.arguments.isNotEmpty()) return null
                val id = selector.callable()?.callableId?.asSingleFqName() ?: return null
                val rule = KotlinSqlFunctionRules.singleOrNull { it.callableFqName == id && it.valueParameterCount == 0 }
                    ?: return null
                Scalar(calls.emit(expr, "compiledUnary", calls.text(rule.sqlFunctionName), receiver.expression)
                    ?: return null, true)
            }
            is FirWhenExpression -> conditional(expr)
            else -> binary(expr, expr.comparison() ?: return null, subject)
        }
    }

    private fun property(expr: FirPropertyAccessExpression): Scalar? {
        val owner = expr.explicitReceiver ?: return Scalar(expr, false)
        val access = owner as? FirPropertyAccessExpression ?: return null
        if (lambda.valueParameters.none { it.symbol == access.callable() }) return null
        if (!owner.resolvedType.isKPojoLikeType(calls.session)) return null
        val name = expr.callable()?.name?.asString() ?: return null
        return Scalar(calls.emit(expr, "compiledColumn", owner, calls.text(name)) ?: return null, true)
    }

    private fun binary(expr: FirExpression, op: Comparison, subject: Scalar?): Scalar? {
        val left = read(op.left, subject) ?: return null
        val right = read(op.right, subject) ?: return null
        if (!left.column && (!right.column || op.kind == "COALESCE")) return null
        return Scalar(calls.emit(expr, "compiledBinary", calls.text(op.kind), left.expression, right.expression)
            ?: return null, true)
    }

    private fun conditional(expr: FirWhenExpression): Scalar? {
        val subject = expr.subjectVariable?.initializer?.let { read(it) ?: return null }
        var fallback: FirExpression? = null
        for (branch in expr.branches.asReversed()) {
            if (branch.hasGuard || branch.result.statements.size != 1) return null
            val value = read(branch.result.lastExpression() as? FirExpression ?: return null)?.expression ?: return null
            if (branch.condition is FirElseIfTrueCondition) {
                fallback = value
            } else {
                val test = read(branch.condition, subject)?.takeIf { it.column } ?: return null
                fallback = calls.emit(expr, "compiledCase", test.expression, value, fallback ?: return null) ?: return null
            }
        }
        return Scalar(fallback ?: return null, true)
    }
}
