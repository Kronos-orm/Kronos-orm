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

import com.kotlinorm.compiler.fir.dsl.dslBody

import com.kotlinorm.compiler.utils.FilteredRowsClassId
import com.kotlinorm.compiler.utils.FunctionKind
import com.kotlinorm.compiler.utils.SqlCallChain
import com.kotlinorm.compiler.utils.SqlModifier
import com.kotlinorm.compiler.fir.KronosConditionDiagnostics as Diagnostics
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactory0
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.references.FirResolvedErrorReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid

private val FirFunctionCall.functionSymbol: FirNamedFunctionSymbol?
    get() {
        // An inapplicable candidate can still expose a symbol. Kotlin owns that diagnostic.
        val reference = calleeReference as? FirResolvedNamedReference ?: return null
        if (reference is FirResolvedErrorReference) return null
        return reference.resolvedSymbol as? FirNamedFunctionSymbol
    }

@OptIn(SymbolInternals::class)
private fun FirFunctionCall.sqlReceiver(): String? {
    val ref = functionSymbol?.fir?.receiverParameter?.typeRef as? FirResolvedTypeRef ?: return null
    return (ref.coneType as? ConeClassLikeType)?.lookupTag?.classId?.asSingleFqName()?.asString()
}

private fun FirFunctionCall.kind() = FunctionKind.resolve(sqlReceiver())

private fun FirFunctionCall.sqlCallChain() =
    SqlCallChain(this, { it.modifier() }, { it.explicitReceiver as? FirFunctionCall })

internal fun FirFunctionCall.isSqlAggregate() = when (sqlCallChain().base.kind()) {
    FunctionKind.OTHER, FunctionKind.SCALAR, FunctionKind.WINDOW -> false
    else -> true
}

private fun FirFunctionCall.modifier() =
    SqlModifier.resolve(functionSymbol?.callableId?.classId?.asFqNameString(), calleeReference.name.asString())

internal fun FirFunctionCall.isSqlOver() = modifier() == SqlModifier.OVER

private fun SqlCallChain<FirFunctionCall>.invalidCombination(): KtDiagnosticFactory0? {
    val kind = base.kind()
    val keys = parts.keys
    if (duplicate != null || keys.zipWithNext().any { (outer, inner) -> outer.ordinal <= inner.ordinal })
        return Diagnostics.MODIFIER_ORDER
    if (SqlModifier.OVER in keys && SqlModifier.OVER !in kind.allowed) return Diagnostics.INVALID_OVER
    if (!kind.allowed.containsAll(keys)) return Diagnostics.INVALID_MODIFIER
    return when (kind.required?.takeUnless { it in keys }) {
        SqlModifier.OVER -> Diagnostics.WINDOW_REQUIRES_OVER
        SqlModifier.WITHIN -> Diagnostics.MISSING_WITHIN
        else -> null
    }
}

private fun FirFunctionCall.isOrmCall() =
    functionSymbol?.callableId?.packageName?.asString()?.startsWith("com.kotlinorm.orm.") == true

private fun FirFunctionCall.clauseName() = when (val name = calleeReference.name.asString()) {
    "map" -> "select"
    else -> name
}

internal object SqlFunctionChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    private val terminals = setOf("build", "toList", "toMapList", "toMap", "toMapOrNull", "first", "firstOrNull")

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (!expression.isOrmCall()) return
        val clause = expression.clauseName()
        val report: (FirElement, KtDiagnosticFactory0) -> Unit = { element, diagnostic ->
            reporter.reportOn(element.source, diagnostic)
        }
        if (clause in terminals) checkQueryShape(expression, report)
        if (clause == "update") {
            val owner = expression.functionSymbol?.callableId?.classId
            val diagnostic = when {
                owner == FilteredRowsClassId -> Diagnostics.INVALID_FILTERED_UPDATE
                owner?.asFqNameString() == "com.kotlinorm.orm.upsert.UpsertClause" -> Diagnostics.INVALID_CONFLICT_UPDATE
                else -> null
            }
            // Only a fully lowered callback is safe. A fallback could invoke a real entity setter.
            if (diagnostic != null) {
                val argument = expression.argumentList.arguments.singleOrNull()
                val lambda = (argument as? FirAnonymousFunctionExpression)?.anonymousFunction
                if (lambda == null || lambda.dslBody === lambda.body) report(argument ?: expression, diagnostic)
            }
        }
        expression.argumentList.arguments.filterIsInstance<FirAnonymousFunctionExpression>().forEach {
            it.anonymousFunction.dslBody?.accept(FunctionVisitor(clause, report))
        }
    }
}

/** A derived SELECT gets its own visitor. An OVER consumes its direct function as
 * a window operation, so SUM(COUNT(...)) OVER (...) has one ordinary aggregate. */
private class FunctionVisitor(
    private val clause: String,
    private val report: (FirElement, KtDiagnosticFactory0) -> Unit,
) : FirDefaultVisitorVoid() {
    private var aggregateDepth = 0
    private var windowDepth = 0

    override fun visitElement(element: FirElement) = element.acceptChildren(this)

    override fun visitAnonymousFunctionExpression(anonymousFunctionExpression: FirAnonymousFunctionExpression) {
        // A nested query owns its lambdas. Do not inherit the outer aggregate depth.
    }

    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        if (functionCall.modifier() != null || functionCall.kind().allowed.isNotEmpty()) {
            visitChain(functionCall)
            return
        }
        if (functionCall.functionSymbol?.callableId?.classId?.asFqNameString() ==
            "com.kotlinorm.functions.bundled.exts.PostgresFunctions") {
            report(functionCall, Diagnostics.POSTGRES_FUNCTION)
        }
        functionCall.acceptChildren(this)
    }

    private fun visitChain(call: FirFunctionCall) {
        val chain = call.sqlCallChain()
        if (chain.base.calleeReference is FirResolvedErrorReference) return
        chain.invalidCombination()?.let {
            report(call, it)
            return
        }
        val window = SqlModifier.OVER in chain.parts
        if (window) {
            checkWindowPosition(call)
            windowDepth++
            chain.base.acceptChildren(this)
        } else {
            visitAggregate(chain.base)
        }
        for ((kind, part) in chain.parts) {
            if (kind != SqlModifier.OVER) aggregateDepth++
            visitArguments(part)
            if (kind != SqlModifier.OVER) aggregateDepth--
        }
        if (window) windowDepth--
    }

    private fun visitArguments(call: FirFunctionCall) {
        for (argument in call.argumentList.arguments) {
            if (argument is FirAnonymousFunctionExpression) argument.anonymousFunction.dslBody?.accept(this)
            else argument.accept(this)
        }
    }

    private fun visitAggregate(call: FirFunctionCall) {
        when {
            aggregateDepth > 0 -> report(call, Diagnostics.NESTED_AGGREGATE)
            clause in forbiddenAggregates -> report(call, Diagnostics.AGGREGATE_POSITION)
        }
        val column = call.argumentList.arguments.singleOrNull() as? FirPropertyAccessExpression
        if (call.calleeReference.name.asString() == "count" && column != null &&
            (column.resolvedType as? ConeClassLikeType)?.isMarkedNullable == true && clause == "select") {
            report(call, Diagnostics.NULLABLE_COUNT)
        }
        aggregateDepth++
        call.acceptChildren(this)
        aggregateDepth--
    }

    private fun checkWindowPosition(call: FirFunctionCall) {
        when {
            windowDepth > 0 || aggregateDepth > 0 -> report(call, Diagnostics.NESTED_WINDOW)
            clause !in windowClauses -> report(call, Diagnostics.WINDOW_POSITION)
        }
    }

    private companion object {
        val forbiddenAggregates = setOf("where", "filter", "on", "groupBy", "leftJoin", "rightJoin", "innerJoin", "fullJoin", "set", "update")
        val windowClauses = setOf("select", "orderBy")
    }
}

/** Check only an uninterrupted chain at consumption. A stored or mutated query may
 * acquire GROUP BY later. Derived SELECTs start a fresh column namespace. */
private fun queryClauses(terminal: FirFunctionCall): Map<String, FirFunctionCall> {
    val clauses = mutableMapOf<String, FirFunctionCall>()
    var current = terminal.explicitReceiver as? FirFunctionCall
    while (current != null && current.isOrmCall()) {
        val name = current.clauseName()
        clauses[name] = current
        if (name == "select") break
        current = current.explicitReceiver as? FirFunctionCall
    }
    return clauses
}

private fun checkQueryShape(terminal: FirFunctionCall, report: (FirElement, KtDiagnosticFactory0) -> Unit) {
    val clauses = queryClauses(terminal)
    val selected = clauses["select"]?.columns() ?: return
    selected.checkGrouping(clauses["groupBy"]?.columns(), clauses["having"]?.columns(), report)
    if ("distinct" in clauses) {
        val ordering = clauses["orderBy"]?.columns() ?: return
        selected.checkDistinctOrder(ordering, report)
    }
}

private fun ColumnVisitor.checkGrouping(
    grouped: ColumnVisitor?,
    having: ColumnVisitor?,
    report: (FirElement, KtDiagnosticFactory0) -> Unit,
) {
    if (grouped == null && !aggregate && having?.aggregate != true) return
    val keys = grouped?.references?.keys.orEmpty()
    for ((name, element) in references + having?.references.orEmpty()) {
        if (name !in keys) report(element, Diagnostics.UNGROUPED_COLUMN)
    }
}

private fun ColumnVisitor.checkDistinctOrder(
    ordering: ColumnVisitor,
    report: (FirElement, KtDiagnosticFactory0) -> Unit,
) {
    val visible = outputs + references.keys
    for ((name, element) in ordering.references) {
        if (name !in visible) report(element, Diagnostics.DISTINCT_ORDER)
    }
}

private fun FirFunctionCall.columns(): ColumnVisitor? {
    val body = argumentList.arguments.filterIsInstance<FirAnonymousFunctionExpression>()
        .singleOrNull()?.anonymousFunction ?: return null
    val expression = body.dslBody?.lastExpression() ?: return null
    val visitor = ColumnVisitor(body.valueParameters.projectionSourceValueAccessors())
    expression.accept(visitor)
    return visitor
}

private class ColumnVisitor(private val source: ProjectionSourceValueAccessors) : FirDefaultVisitorVoid() {
    val references = linkedMapOf<String, FirPropertyAccessExpression>()
    val outputs = mutableSetOf<String>()
    var aggregate = false

    override fun visitElement(element: FirElement) = element.acceptChildren(this)

    override fun visitAnonymousFunctionExpression(anonymousFunctionExpression: FirAnonymousFunctionExpression) = Unit

    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        if (functionCall.isSqlOver()) return
        if (functionCall.isSqlAggregate()) {
            aggregate = true
            return
        }
        if (functionCall.calleeReference.name.asString() == "alias") {
            functionCall.argumentList.arguments.firstOrNull()?.stringLiteralValue()?.let(outputs::add)
        }
        functionCall.acceptChildren(this)
    }

    override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
        val receiver = propertyAccessExpression.explicitReceiver as? FirPropertyAccessExpression
        val symbol = (receiver?.calleeReference as? FirResolvedNamedReference)?.resolvedSymbol
        if (symbol != null && source.symbols.any { it == symbol }) {
            references[propertyAccessExpression.calleeReference.name.asString()] = propertyAccessExpression
        }
        propertyAccessExpression.acceptChildren(this)
    }
}
