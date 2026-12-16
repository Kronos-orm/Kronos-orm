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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRules
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.*
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentListImpl
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.references.builder.buildImplicitThisReference
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.ConstantValueKind

/** Build resolved calls in the current session. No source offsets or cross-session symbols. */
internal class FirRuntimeCalls(val session: FirSession) {
    fun text(value: String) = buildLiteralExpression(null, ConstantValueKind.String, value, setType = true)

    fun emit(origin: FirExpression, name: String, vararg args: FirExpression): FirFunctionCall? =
        invoke(origin, FqName("com.kotlinorm.functions.$name"), *args)

    fun invoke(origin: FirExpression, id: FqName, vararg args: FirExpression): FirFunctionCall? {
        val symbol = session.symbolProvider.getTopLevelFunctionSymbols(id.parent(), id.shortName()).singleOrNull()
            ?: return null
        val parameters = symbol.fir.valueParameters
        if (parameters.size < args.size || parameters.drop(args.size).any { it.defaultValue == null }) return null
        val result = symbol.fir.returnTypeRef as? FirResolvedTypeRef ?: return null
        val raw = buildArgumentList { arguments.addAll(args) }
        return buildFunctionCall {
            source = origin.source
            coneTypeOrNull = result.coneType
            argumentList = FirResolvedArgumentListImpl(raw, args.zip(parameters).toMap(linkedMapOf()))
            calleeReference = buildResolvedNamedReference {
                name = symbol.name
                resolvedSymbol = symbol
            }
        }
    }
}

private fun FirQualifiedAccessExpression.callable() =
    (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirCallableSymbol<*>

private data class Scalar(val expression: FirExpression, val column: Boolean)

private data class Comparison(val kind: String, val left: FirExpression, val right: FirExpression)

private fun FirExpression.comparison(): Comparison? = when (this) {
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
private class ScalarPass(val calls: FirRuntimeCalls, val lambda: FirAnonymousFunction) {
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

private class ConditionPass(val scalar: ScalarPass, val scope: () -> FirExpression) {
    fun predicate(expr: FirExpression): FirExpression? {
        val op = expr.comparison() ?: return null
        val calls = scalar.calls
        if (expr is FirBooleanOperatorExpression) {
            return calls.emit(expr, "compiledPredicate", scope(), calls.text(op.kind),
                predicate(op.left) ?: return null, predicate(op.right) ?: return null)
        }
        val left = scalar.read(op.left)?.takeIf { it.column } ?: return null
        val right = scalar.read(op.right)?.takeUnless { it.column } ?: return null
        val kind = if (op.right is FirLiteralExpression && op.right.value == null) {
            if (op.kind == "EQ") "NULL" else "NOT_NULL"
        } else op.kind
        return calls.emit(expr, "compiledPredicate", scope(), calls.text(kind), left.expression, right.expression)
    }
}

internal class FirSqlPasses(private val calls: FirRuntimeCalls) {
    private val callbacks = setOf("where", "having", "orderBy", "cascade", "leftJoin", "innerJoin", "rightJoin", "fullJoin")

    fun returnType(symbol: FirNamedFunctionSymbol, arguments: List<FirExpression>): FirResolvedTypeRef? {
        if (symbol.name.asString() !in callbacks || !symbol.callableId.packageName.asString().startsWith("com.kotlinorm.orm.")) return null
        if (arguments.singleOrNull() !is FirAnonymousFunctionExpression) return null
        return symbol.fir.returnTypeRef as? FirResolvedTypeRef
    }

    fun rewrite(call: FirFunctionCall) {
        val lambda = (call.argumentList.arguments.singleOrNull() as? FirAnonymousFunctionExpression)
            ?.anonymousFunction ?: return
        val receiver = lambda.receiverParameter ?: return
        val type = (receiver.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return
        val body = lambda.body ?: return
        val tail = body.statements.singleOrNull() ?: return
        val expr = body.lastExpression() as? FirExpression ?: return
        fun scope() = buildThisReceiverExpression {
            coneTypeOrNull = type
            isImplicit = true
            calleeReference = buildImplicitThisReference { boundSymbol = receiver.symbol }
        }
        val scalar = ScalarPass(calls, lambda)
        val replacements = when (type.lookupTag.classId) {
            KTableForSelectClassId -> expr.projectionItems().map { item ->
                val value = item.projectionStatementOrNull() as? FirExpression ?: return
                val aliasCall = (value as? FirFunctionCall)?.takeIf {
                    it.callable()?.callableId?.classId == KTableForSelectClassId && it.calleeReference.name.asString() == "alias"
                }
                val alias = if (aliasCall == null) "" else
                    aliasCall.argumentList.arguments.singleOrNull()?.stringLiteralValue() ?: return
                val result = scalar.read(aliasCall?.explicitReceiver ?: value)?.takeIf { it.column } ?: return
                if (aliasCall == null && value !is FirPropertyAccessExpression) return
                calls.emit(value, "compiledProject", scope(), result.expression, calls.text(alias)) ?: return
            }
            KTableForSortClassId -> expr.projectionItems().map { item ->
                val value = item.projectionStatementOrNull() as? FirExpression ?: return
                val direction = (value as? FirFunctionCall)?.takeIf {
                    it.callable()?.callableId?.packageName?.asString()?.startsWith("com.kotlinorm.") == true &&
                        it.calleeReference.name.asString() in setOf("asc", "desc")
                }
                val result = scalar.read(direction?.explicitReceiver ?: value)?.takeIf { it.column } ?: return
                calls.emit(value, "compiledSort", scope(), result.expression,
                    calls.text(direction?.calleeReference?.name?.asString() ?: "asc")) ?: return
            }
            KTableForConditionClassId -> {
                val predicate = ConditionPass(scalar, ::scope).predicate(expr) ?: return
                listOf(calls.emit(expr, "compiledFilter", scope(), predicate) ?: return)
            }
            else -> return
        }
        if (replacements.isEmpty()) return
        lambda.replaceBody(buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            statements.addAll(replacements.dropLast(1))
            statements += if (tail is FirReturnExpression) buildReturnExpression {
                source = tail.source
                target = tail.target
                result = replacements.last()
            } else replacements.last()
        })
    }
}
