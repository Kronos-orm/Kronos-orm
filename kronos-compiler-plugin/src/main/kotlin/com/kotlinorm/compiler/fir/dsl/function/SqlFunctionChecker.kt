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

package com.kotlinorm.compiler.fir.dsl.function

import com.kotlinorm.compiler.fir.utils.ProjectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.callback
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.hasCompiledDslBody
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.projectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.projectionAliasValue
import com.kotlinorm.compiler.utils.FilteredRowsClassId
import com.kotlinorm.compiler.utils.PostgresFunctionsClassId
import com.kotlinorm.compiler.utils.SelectAliasFunctionNameIdentifier
import com.kotlinorm.compiler.utils.SqlCallChain
import com.kotlinorm.compiler.utils.SqlModifier
import com.kotlinorm.compiler.utils.UpdateFunctionName
import com.kotlinorm.compiler.utils.UpsertClauseClassId
import com.kotlinorm.compiler.utils.isOrmOperation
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
import org.jetbrains.kotlin.fir.references.FirResolvedErrorReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import com.kotlinorm.compiler.fir.dsl.condition.KronosConditionDiagnostics as Diagnostics






/**
 * Check uniqueness and source order before validating which modifiers the base function accepts.
 * Report a missing required modifier separately so a window or ordered-set function can point
 * to the operation that would make it valid.
 */
private fun SqlCallChain<FirFunctionCall>.invalidCombination(): KtDiagnosticFactory0? {
    val kind = base.sqlFunctionKind()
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
    functionSymbol?.callableId?.isOrmOperation() == true

/** A clause is identified from its resolved function, including calls made through import aliases. */
private fun FirFunctionCall.clause(): SqlClause =
    SqlClause.resolve(functionSymbol?.callableId?.callableName)

internal object SqlFunctionChecker : FirFunctionCallChecker(MppCheckerKind.Common) {

    /**
     * Validate recognized ORM calls using the original callback bodies. At the query terminal
     * the entire contiguous clause chain is available for cross-clause checks.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (!expression.isOrmCall()) return
        val clause = expression.clause()
        val report: (FirElement, KtDiagnosticFactory0) -> Unit = { element, diagnostic ->
            reporter.reportOn(element.source, diagnostic)
        }
        if (clause == SqlClause.TERMINAL) checkQueryShape(expression, report)
        checkAssignmentLowering(expression, report)
        expression.argumentList.arguments.filterIsInstance<FirAnonymousFunctionExpression>().forEach {
            it.anonymousFunction.dslBody?.accept(FunctionVisitor(clause, report))
        }
    }

    /** These update overloads permit scoped assignments to immutable entity fields.
     * Executing an untransformed setter would mutate the entity instead of recording SQL.
     */
    private fun checkAssignmentLowering(
        expression: FirFunctionCall,
        report: (FirElement, KtDiagnosticFactory0) -> Unit
    ) {
        val id = expression.functionSymbol?.callableId ?: return
        if (id.callableName != UpdateFunctionName) return
        val diagnostic = when (id.classId) {
            FilteredRowsClassId -> Diagnostics.INVALID_FILTERED_UPDATE
            UpsertClauseClassId -> Diagnostics.INVALID_CONFLICT_UPDATE
            else -> return
        }
        val argument = expression.argumentList.arguments.singleOrNull()
        if (argument?.callback()?.hasCompiledDslBody != true) report(argument ?: expression, diagnostic)
    }
}

/** A derived SELECT gets its own visitor. An OVER consumes its direct function as
 * a window operation, so SUM(COUNT(...)) OVER (...) has one ordinary aggregate. */
private class FunctionVisitor(
    private val clause: SqlClause,
    private val report: (FirElement, KtDiagnosticFactory0) -> Unit,
) : FirDefaultVisitorVoid() {
    private var aggregateDepth = 0
    private var windowDepth = 0

    override fun visitElement(element: FirElement) = element.acceptChildren(this)

    override fun visitAnonymousFunctionExpression(anonymousFunctionExpression: FirAnonymousFunctionExpression) {
        // A nested query owns its lambdas. Do not inherit the outer aggregate depth.
    }

    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        if (functionCall.sqlModifier() != null || functionCall.sqlFunctionKind().allowed.isNotEmpty()) {
            visitChain(functionCall)
            return
        }
        if (functionCall.functionSymbol?.callableId?.classId == PostgresFunctionsClassId) {
            report(functionCall, Diagnostics.POSTGRES_FUNCTION)
        }
        functionCall.acceptChildren(this)
    }

    /**
     * Check the modifier chain as one operation. OVER makes its direct operand a window
     * operation, so ordinary aggregates in that operand can still run over grouped rows.
     * Arguments of other modifiers run in aggregate context.
     */
    private fun visitChain(call: FirFunctionCall) {
        val chain = call.sqlCallChain()
        if (chain.base.calleeReference is FirResolvedErrorReference) return
        chain.invalidCombination()?.let {
            report(call, it)
            return
        }
        // A grouped aggregate can feed a window, but a window cannot contain another window.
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

    /**
     * Check whether the clause permits an aggregate and whether another aggregate encloses it.
     * Also flag projection counts over nullable columns, whose NULL rows SQL skips.
     */
    private fun visitAggregate(call: FirFunctionCall) {
        when {
            aggregateDepth > 0 -> report(call, Diagnostics.NESTED_AGGREGATE)
            !clause.allowsAggregates -> report(call, Diagnostics.AGGREGATE_POSITION)
        }
        val column = call.argumentList.arguments.singleOrNull() as? FirPropertyAccessExpression
        if (call.calleeReference.name.asString() == "count" && column != null &&
            (column.resolvedType as? ConeClassLikeType)?.isMarkedNullable == true && clause == SqlClause.SELECT) {
            report(call, Diagnostics.NULLABLE_COUNT)
        }
        aggregateDepth++
        call.acceptChildren(this)
        aggregateDepth--
    }

    private fun checkWindowPosition(call: FirFunctionCall) {
        when {
            windowDepth > 0 || aggregateDepth > 0 -> report(call, Diagnostics.NESTED_WINDOW)
            !clause.allowsWindows -> report(call, Diagnostics.WINDOW_POSITION)
        }
    }
}

/** Check only an uninterrupted chain at consumption. A stored or mutated query may
 * acquire GROUP BY later. Derived SELECTs start a fresh column namespace. */
private fun queryClauses(terminal: FirFunctionCall): Map<SqlClause, FirFunctionCall> {
    val clauses = mutableMapOf<SqlClause, FirFunctionCall>()
    var current = terminal.explicitReceiver as? FirFunctionCall
    while (current != null) {
        if (!current.isOrmCall()) break
        val name = current.clause()
        clauses[name] = current
        if (name == SqlClause.SELECT) break
        current = current.explicitReceiver as? FirFunctionCall
    }
    return clauses
}

private fun checkQueryShape(terminal: FirFunctionCall, report: (FirElement, KtDiagnosticFactory0) -> Unit) {
    val clauses = queryClauses(terminal)
    val selected = clauses[SqlClause.SELECT]?.columns() ?: return
    selected.checkGrouping(clauses[SqlClause.GROUP_BY]?.columns(), clauses[SqlClause.HAVING]?.columns(), report)
    if (SqlClause.DISTINCT in clauses) {
        val ordering = clauses[SqlClause.ORDER_BY]?.columns() ?: return
        selected.checkDistinctOrder(ordering, report)
    }
}

/**
 * Require bare fields referenced by SELECT or HAVING to appear in GROUP BY when the query groups or
 * aggregates. A plain non-aggregate projection has no such restriction.
 */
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

    /**
     * Record aggregate presence and explicit output aliases for grouping and DISTINCT checks.
     * Do not count columns consumed by a window or aggregate as bare projected references.
     */
    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        if (functionCall.isSqlOver()) return
        if (functionCall.isSqlAggregate()) {
            aggregate = true
            return
        }
        if (functionCall.functionSymbol?.name == SelectAliasFunctionNameIdentifier) {
            functionCall.argumentList.arguments.firstOrNull()?.projectionAliasValue()?.let(outputs::add)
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
