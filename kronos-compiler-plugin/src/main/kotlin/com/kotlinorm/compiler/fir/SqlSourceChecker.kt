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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.KotlinSqlFunctionRules
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirDeclarationChecker
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirComparisonExpression
import org.jetbrains.kotlin.fir.expressions.FirElvisExpression
import org.jetbrains.kotlin.fir.expressions.FirEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenSubjectExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import java.util.WeakHashMap

/** No FIR objects escape into the plan. Positions are local to one resolved file symbol. */
internal data class SqlSourceExpr(
    val start: Int, val end: Int, val operation: String,
    val operands: List<SqlSourceExpr> = emptyList()
) {
    val usesColumn: Boolean = operation == "COLUMN" || operands.any { it.usesColumn }
}

internal object SqlSourcePlans {
    private val files = WeakHashMap<FirFileSymbol, MutableMap<Int, SqlSourceExpr>>()

    @Synchronized
    fun record(file: FirFileSymbol, expressions: List<SqlSourceExpr>) {
        if (expressions.isEmpty()) return
        val plans = files.getOrPut(file) { mutableMapOf() }
        for (expression in expressions) plans[expression.end] = expression
    }

    @Synchronized
    fun find(file: FirFileSymbol, start: Int, end: Int): SqlSourceExpr? =
        files[file]?.get(end)?.takeIf { it.start == start }
}

internal object SqlSourceChecker : FirDeclarationChecker<FirAnonymousFunction>(MppCheckerKind.Common) {
    private val scopes = setOf(KTableForConditionClassId, KTableForSelectClassId, KTableForSortClassId)

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirAnonymousFunction) {
        val type = declaration.receiverParameter?.typeRef as? FirResolvedTypeRef ?: return
        if ((type.coneType as? ConeClassLikeType)?.lookupTag?.classId !in scopes) return
        val file = context.containingFileSymbol ?: return
        val analyzer = SqlSourceAnalyzer(context.session)
        declaration.body?.accept(analyzer)
        SqlSourcePlans.record(file, analyzer.plans)
    }
}

private class SqlSourceAnalyzer(private val session: FirSession) : FirDefaultVisitorVoid() {
    val plans = mutableListOf<SqlSourceExpr>()

    override fun visitElement(element: FirElement) {
        element.acceptChildren(this)
    }

    override fun visitAnonymousFunction(anonymousFunction: FirAnonymousFunction) = Unit

    override fun visitElvisExpression(elvisExpression: FirElvisExpression) = collect(elvisExpression)
    override fun visitWhenExpression(whenExpression: FirWhenExpression) = collect(whenExpression)
    override fun visitSafeCallExpression(safeCallExpression: FirSafeCallExpression) = collect(safeCallExpression)

    private fun collect(expression: FirExpression) {
        expression.acceptChildren(this)
        read(expression)?.takeIf { it.usesColumn }?.let(plans::add)
    }

    private fun FirExpression.node(operation: String, args: List<SqlSourceExpr> = emptyList()): SqlSourceExpr? {
        val range = source ?: return null
        return SqlSourceExpr(range.startOffset, range.endOffset, operation, args)
    }

    private fun read(expr: FirExpression, subject: SqlSourceExpr? = null): SqlSourceExpr? {
        fun binary(op: String, a: FirExpression?, b: FirExpression?): SqlSourceExpr? {
            val left = read(a ?: return null, subject) ?: return null
            val right = read(b ?: return null, subject) ?: return null
            return expr.node(op, listOf(left, right))
        }
        return when (expr) {
            is FirSmartCastExpression -> read(expr.originalExpression, subject)
            is FirWrappedExpression -> read(expr.expression, subject)
            is FirWhenSubjectExpression -> subject
            is FirLiteralExpression -> expr.node("VALUE")
            is FirPropertyAccessExpression -> property(expr)
            is FirElvisExpression -> binary("COALESCE", expr.lhs, expr.rhs)?.takeIf { it.operands.first().usesColumn }
            is FirSafeCallExpression -> safeCall(expr)
            is FirWhenExpression -> conditional(expr)
            is FirComparisonExpression -> with(expr.compareToCall) {
                binary(expr.operation.name, explicitReceiver, argumentList.arguments.singleOrNull())
            }
            is FirEqualityOperatorCall -> with(expr.argumentList.arguments) {
                if (expr.operation.name !in setOf("EQ", "NOT_EQ")) null
                else binary(expr.operation.name, firstOrNull(), lastOrNull())
            }
            is FirBooleanOperatorExpression -> binary(expr.kind.name, expr.leftOperand, expr.rightOperand)
            else -> null
        }
    }

    private fun property(expr: FirPropertyAccessExpression): SqlSourceExpr? {
        val receiver = expr.explicitReceiver ?: return expr.node("VALUE")
        val type = receiver.resolvedType as? ConeClassLikeType ?: return null
        if (type.lookupTag.classId == KTableForConditionClassId) return null
        if (!type.isKPojoLikeType(session) && type.lookupTag.classId.packageFqName != GeneratedProjectionPackageFqName) return null
        return expr.node("COLUMN")
    }

    private fun safeCall(expr: FirSafeCallExpression): SqlSourceExpr? {
        val receiver = read(expr.receiver)?.takeIf { it.usesColumn } ?: return null
        val selector = expr.selector as? FirQualifiedAccessExpression ?: return null
        val symbol = (selector.calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirCallableSymbol<*> ?: return null
        val name = symbol.callableId.asSingleFqName()
        if (KotlinSqlFunctionRules.none { it.callableFqName == name }) return null
        return expr.node("SAFE", listOf(receiver))
    }

    private fun conditional(expr: FirWhenExpression): SqlSourceExpr? {
        val subject = expr.subjectVariable?.initializer?.let { read(it) ?: return null }
        val args = mutableListOf<SqlSourceExpr>()
        var sql = false
        for (branch in expr.branches) {
            if (branch.hasGuard || branch.result.statements.size != 1) return null
            if (branch.condition !is FirElseIfTrueCondition) {
                val condition = read(branch.condition, subject) ?: return null
                sql = sql || condition.usesColumn
                args += condition
            }
            val result = branch.result.lastExpression() as? FirExpression ?: return null
            args += read(result) ?: return null
        }
        if (args.size < 3 || args.size % 2 == 0) return null
        return expr.node(if (sql) "CASE" else "CHOICE", args)
    }
}
