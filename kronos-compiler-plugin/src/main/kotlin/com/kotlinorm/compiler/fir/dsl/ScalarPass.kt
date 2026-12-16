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

import org.jetbrains.kotlin.name.CallableId
import com.kotlinorm.compiler.fir.lastExpression
import com.kotlinorm.compiler.fir.isKPojoLikeType
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirComparisonExpression
import org.jetbrains.kotlin.fir.expressions.FirElvisExpression
import org.jetbrains.kotlin.fir.expressions.FirEqualityOperatorCall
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
import org.jetbrains.kotlin.fir.references.FirResolvedErrorReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.ConeClassLikeType

internal fun FirQualifiedAccessExpression.callable() =
    (calleeReference as? FirResolvedNamedReference)?.takeUnless { it is FirResolvedErrorReference }
        ?.resolvedSymbol as? FirCallableSymbol<*>

internal data class Scalar(val expression: FirExpression, val column: Boolean)

internal data class Comparison(val kind: String, val left: FirExpression, val right: FirExpression) {
    /** A positive WHERE equality against a non-null value rejects both UNKNOWN and false.
     * In a projected Boolean, or for !=, the difference is observable. */
    fun sqlKind(rows: RowBindings, predicate: Boolean): String {
        if (kind != "EQ" && kind != "NOT_EQ") return kind
        val lhs = rows.mayBeNull(left)
        val rhs = rows.mayBeNull(right)
        if (!requiresNullSafeEquality(lhs, rhs, predicate)) return kind
        return if (kind == "EQ") "NULL_SAFE_EQ" else "NULL_SAFE_NE"
    }

    private fun requiresNullSafeEquality(lhs: Boolean, rhs: Boolean, predicate: Boolean): Boolean =
        if (predicate && kind == "EQ") lhs && rhs else lhs || rhs
}

internal fun CallableId.isBooleanNot(): Boolean =
    callableName.asString() == "not" && classId?.asFqNameString() == "kotlin.Boolean"

private fun FirFunctionCall.negatedEquality(): Comparison? {
    if (callable()?.callableId?.isBooleanNot() != true) return null
    val comparison = (explicitReceiver as? FirEqualityOperatorCall)?.comparison() ?: return null
    return comparison.copy(kind = if (comparison.kind == "EQ") "NOT_EQ" else "EQ")
}

internal fun FirExpression.comparison(): Comparison? = when (this) {
    is FirFunctionCall -> negatedEquality()
    is FirComparisonExpression -> compareToCall.explicitReceiver?.let {
        Comparison(operation.name, it, compareToCall.argumentList.arguments.single())
    }
    is FirEqualityOperatorCall -> if (operation.name in setOf("EQ", "NOT_EQ")) {
        Comparison(operation.name, argumentList.arguments.first(), argumentList.arguments.last())
    } else null
    is FirBooleanOperatorExpression -> Comparison(kind.name, leftOperand, rightOperand)
    else -> null
}

/** Resolve row identity by symbol, including explicitly named and shadowed lambda parameters. */
internal class RowBindings(
    private val rows: List<FirValueParameterSymbol>,
    val isConflict: Boolean,
    private val optionalRows: Set<FirValueParameterSymbol> = emptySet()
) {
    fun mayBeNull(expression: FirExpression): Boolean =
        nullExtended(expression) || (expression.coneTypeOrNull as? ConeClassLikeType)?.isMarkedNullable != false

    fun nullExtended(expression: FirExpression): Boolean {
        val field = expression as? FirPropertyAccessExpression ?: return false
        val receiver = field.explicitReceiver as? FirPropertyAccessExpression ?: return false
        return optionalRows.any { it == receiver.callable() }
    }

    fun contains(access: FirPropertyAccessExpression) = rows.any { it == access.callable() }

    fun ownsTarget(property: FirPropertyAccessExpression): Boolean {
        val receiver = property.explicitReceiver as? FirPropertyAccessExpression ?: return false
        return rows.isNotEmpty() && rows.first() == receiver.callable()
    }
}

/** SQL control flow is driven by a column. Captured Kotlin values retain their own evaluation rules. */
internal class ScalarPass(val calls: FirRuntimeCalls, val rows: RowBindings) {
    private val functions = FunctionPass(this)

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

    private fun operation(expr: FirExpression, subject: Scalar?): Scalar? = when (expr) {
        is FirElvisExpression -> binary(expr, Comparison("COALESCE", expr.lhs, expr.rhs), subject)
        is FirSafeCallExpression -> safeCall(expr)
        is FirWhenExpression -> conditional(expr)
        else -> {
            val result = expr.comparison()?.let { binary(expr, it, subject) }
            if (result == null && expr is FirFunctionCall) functions.resolve(expr) else result
        }
    }

    private fun safeCall(expr: FirSafeCallExpression): Scalar? {
        val receiver = read(expr.receiver)?.takeIf { it.column } ?: return null
        val selector = expr.selector as? FirQualifiedAccessExpression ?: return null
        return functions.kotlin(selector, receiver)
    }

    private fun property(expr: FirPropertyAccessExpression): Scalar? {
        val owner = expr.explicitReceiver ?: return Scalar(expr, false)
        if (expr.callable()?.callableId?.asSingleFqName()?.asString() == "kotlin.String.length") {
            return functions.kotlin(expr, read(owner) ?: return null)
        }
        return column(expr, owner as? FirPropertyAccessExpression ?: return null)
    }

    private fun column(expr: FirPropertyAccessExpression, owner: FirPropertyAccessExpression): Scalar? {
        if (!rows.contains(owner)) return null
        if (!owner.resolvedType.isKPojoLikeType(calls.session)) return null
        val name = expr.callable()?.name?.asString() ?: return null
        val reader = when {
            !rows.isConflict -> "compiledColumn"
            rows.ownsTarget(expr) -> "compiledCurrent"
            else -> "compiledIncoming"
        }
        return Scalar(calls.emit(expr, reader, owner, calls.text(name)) ?: return null, true)
    }

    private fun binary(expr: FirExpression, op: Comparison, subject: Scalar?): Scalar? {
        val left = read(op.left, subject) ?: return null
        val right = read(op.right, subject) ?: return null
        if (!left.column && (!right.column || op.kind == "COALESCE")) return null
        return Scalar(calls.emit(expr, "compiledBinary", calls.text(op.sqlKind(rows, predicate = false)), left.expression, right.expression)
            ?: return null, true)
    }

    private fun conditional(expr: FirWhenExpression): Scalar? {
        val subject = expr.subjectVariable?.initializer?.let { read(it) ?: return null }
        var fallback: FirExpression? = null
        for (branch in expr.branches.asReversed()) {
            fallback = caseBranch(expr, branch, subject, fallback) ?: return null
        }
        return Scalar(fallback ?: return null, true)
    }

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
        return calls.emit(expr, "compiledCase", test.expression, value, fallback ?: return null)
    }
}
