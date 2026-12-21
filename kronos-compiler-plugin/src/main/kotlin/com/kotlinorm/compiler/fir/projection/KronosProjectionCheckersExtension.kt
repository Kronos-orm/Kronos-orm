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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.dsl.insert.InsertRows
import com.kotlinorm.compiler.fir.dsl.insert.insertRows
import com.kotlinorm.compiler.fir.dsl.condition.KronosConditionDiagnostics
import com.kotlinorm.compiler.fir.dsl.function.isSqlAggregate
import com.kotlinorm.compiler.fir.dsl.function.isSqlOver
import com.kotlinorm.compiler.fir.resolvers.isKronosColumn
import com.kotlinorm.compiler.fir.transformers.FirSqlTransformer
import com.kotlinorm.compiler.fir.utils.ProjectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.ScalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.collectionLiteralItemsOrNull
import com.kotlinorm.compiler.fir.utils.directLambda
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.hasCompiledDslBody
import com.kotlinorm.compiler.fir.utils.isProjectionPair
import com.kotlinorm.compiler.fir.utils.isProjectionSourceValueAccess
import com.kotlinorm.compiler.fir.utils.isQueryTake
import com.kotlinorm.compiler.fir.utils.isSelectableType
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.projectionItems
import com.kotlinorm.compiler.fir.utils.projectionSourceValueAccessors
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.fir.utils.receiverClassId
import com.kotlinorm.compiler.fir.utils.scalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.selectedTypeArgumentOrNull
import com.kotlinorm.compiler.fir.utils.sourceMinusExcludedProjectionFieldNames
import com.kotlinorm.compiler.fir.utils.stringLiteralValue
import com.kotlinorm.compiler.utils.CompareToFunctionName
import com.kotlinorm.compiler.utils.ContainsFunctionName
import com.kotlinorm.compiler.utils.EqualsFunctionName
import com.kotlinorm.compiler.utils.GeneratedProjectionFieldIdentifierRegex
import com.kotlinorm.compiler.utils.InsertClauseClassId
import com.kotlinorm.compiler.utils.InsertFunctionNames
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.PrimaryKeyAnnotationClassId
import com.kotlinorm.compiler.utils.SelectAliasFunctionNameIdentifier
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.SelectGroupByFunctionName
import com.kotlinorm.compiler.utils.SelectSortingFunctionNames
import com.kotlinorm.compiler.utils.SortAscendingFunctionName
import com.kotlinorm.compiler.utils.SortDescendingFunctionName
import com.kotlinorm.compiler.utils.SubqueryQuantifierFunctionNames
import com.kotlinorm.compiler.utils.UnionOperations
import com.kotlinorm.compiler.utils.UnsafeProjectionOverrideAnnotationClassId
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirOptInUsageBaseChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirOptInUsageBaseChecker.loadExperimentalityForMarkerAnnotation
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.getBooleanArgument
import org.jetbrains.kotlin.fir.declarations.processAllDeclarations
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirErrorExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedErrorAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.references.FirErrorNamedReference
import org.jetbrains.kotlin.fir.references.FirResolvedErrorReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.name.Name

/**
 * Registers FIR checkers for projection DSL constraints that must be visible before IR.
 */
class KronosProjectionCheckersExtension(session: FirSession) : FirAdditionalCheckersExtension(session) {
    /**
     * Installs only expression checkers because projection misuse is expressed through DSL calls.
     */
    override val expressionCheckers: ExpressionCheckers = object : ExpressionCheckers() {
        override val functionCallCheckers: Set<FirFunctionCallChecker> = setOf(KronosSelectProjectionChecker)
    }
}

@OptIn(SymbolInternals::class)
private object KronosSelectProjectionChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    private val ScalarSubqueryCandidateFunctionNames = setOf(
        SelectAliasFunctionNameIdentifier,
        CompareToFunctionName,
        EqualsFunctionName,
        SortAscendingFunctionName,
        SortDescendingFunctionName
    )
    private val PredicateSubqueryFunctionNames = SubqueryQuantifierFunctionNames + ContainsFunctionName
    private val ScalarReceiverOnlyFunctionNames = setOf(
        SelectAliasFunctionNameIdentifier,
        SortAscendingFunctionName,
        SortDescendingFunctionName
    )
    private val ScalarReceiverAndArgumentFunctionNames = setOf(CompareToFunctionName, EqualsFunctionName)

    /**
     * Check projection names and query shapes for calls seen by FIR. Revisit original subquery
     * operations removed by lowering before inspecting the active call, then restrict projection name
     * checks to Kronos select entry points so unrelated Kotlin methods keep their normal semantics.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        checkCallbackSubqueries(expression)
        val inProjection = context.containingDeclarations.filterIsInstance<FirAnonymousFunction>()
            .any { it.receiverClassId() == KTableForSelectClassId }
        checkScalarFirst(expression, inProjection)
        checkScalarTerminalColumnCount(expression, inProjection)
        val name = expression.calleeReference.name
        when {
            name in InsertFunctionNames -> checkInsertSelectValueCount(expression)
            name in ScalarSubqueryCandidateFunctionNames -> checkScalarSubqueryLimitUsage(expression)
            name in PredicateSubqueryFunctionNames -> checkPredicateSubqueryShape(expression)
        }
        if (name in SelectSortingFunctionNames) {
            checkOrderByProjectionOverride(expression)
        }
        if (expression.callable()?.callableId in UnionOperations) checkUnionProjection(expression)
        if (!expression.isKronosSelectCall()) return
        checkSelectProjection(expression)
    }

    /**
     * Check the original scalar expression even if an invalid terminal prevented lowering.
     * For a rewritten body, revisit only calls removed from the active tree. Nested query
     * callbacks retain their own SQL scope and are checked with their own receiver.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkCallbackSubqueries(expression: FirFunctionCall) {
        for (argument in expression.argumentList.arguments) {
            val lambda = argument.directLambda() ?: continue
            val projection = lambda.receiverClassId() == KTableForSelectClassId
            if (projection) completeProjection(lambda)
            val original = lambda.dslBody ?: continue
            if (original === lambda.body) {
                // A failed scalar conversion leaves the original terminal inside the callback.
                if (projection) original.visitCallsInScope { call ->
                    checkScalarFirst(call, true)
                    true
                }
                continue
            }
            val retained = mutableSetOf<FirFunctionCall>()
            lambda.body?.visitCallsInScope { retained.add(it) }
            original.visitCallsInScope { call ->
                if (call in retained) return@visitCallsInScope false
                checkScalarFirst(call, projection)
                checkScalarTerminalColumnCount(call, projection)
                val name = call.calleeReference.name
                if (name in PredicateSubqueryFunctionNames) checkPredicateSubqueryShape(call)
                if (name in ScalarSubqueryCandidateFunctionNames) checkScalarSubqueryLimitUsage(call)
                true
            }
        }
    }

    /**
     * A selector inside with(user) { select { id } } can finish inference after the
     * nested select call. Only retry untouched selectors in batch compilation, when
     * Kotlin has resolved the enclosing receiver and the callback parameter types.
     */
    context(context: CheckerContext)
    private fun completeProjection(lambda: FirAnonymousFunction) {
        if (lambda.hasCompiledDslBody || context.session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return
        FirSqlTransformer(FirRuntimeCalls(context.session)).rewrite(lambda)
    }

    /** Reject the throwing terminal only when it is the result of a scalar projection expression. */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkScalarFirst(call: FirFunctionCall, inProjection: Boolean) {
        if (!inProjection) return
        if (call.scalarQueryTerminal() != ScalarQueryTerminal.FIRST) return
        reporter.reportOn(call.source, KronosProjectionDiagnostics.SCALAR_FIRST_REQUIRES_NULLABLE_RESULT)
    }

    /** Require an explicit one-column generated projection before lowering a nullable scalar query. */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkScalarTerminalColumnCount(call: FirFunctionCall, inProjection: Boolean) {
        if (!inProjection) return
        val terminal = call.scalarQueryTerminal() ?: return
        if (terminal == ScalarQueryTerminal.FIRST) return
        val query = call.explicitReceiver ?: call.extensionReceiver ?: call.dispatchReceiver ?: return
        val queryType = query.safeResolvedType() as? ConeClassLikeType ?: return
        val selectedType = queryType.selectedTypeArgumentOrNull(selectFromIndex = 1) as? ConeClassLikeType ?: return
        val model = KronosProjectionRegistry.find(context.session, selectedType.lookupTag.classId)
        if (model?.fields?.size == 1) return
        reporter.reportOn(call.source, KronosProjectionDiagnostics.SCALAR_SUBQUERY_REQUIRES_SINGLE_COLUMN)
    }

    /** A false result prunes the call and its children from this traversal. */
    private fun FirElement.visitCallsInScope(descend: (FirFunctionCall) -> Boolean) {
        accept(object : FirDefaultVisitorVoid() {
            override fun visitElement(element: FirElement) = element.acceptChildren(this)
            override fun visitAnonymousFunctionExpression(anonymousFunctionExpression: FirAnonymousFunctionExpression) = Unit
            override fun visitFunctionCall(functionCall: FirFunctionCall) {
                if (descend(functionCall)) functionCall.acceptChildren(this)
            }
        })
    }

    /**
     * Validate the output names declared by the original select lambda. Expand multi-column
     * items in selection order, require aliases for unnamed expressions, and apply Kotlin's opt-in
     * rules if another item already claimed the same output name.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkSelectProjection(expression: FirFunctionCall) {
        val lambda = expression.argumentList.arguments.lastOrNull() as? FirAnonymousFunctionExpression ?: return
        val returned = lambda.anonymousFunction.dslBody?.lastExpression()?.projectionExpression() ?: return
        val items = returned.projectionItems()
        if (items.isEmpty()) return
        val sourceType = expression.selectSourceType()
        val sourceFieldNames = sourceType?.sourceFieldNames().orEmpty()
        val sourceValues = lambda.anonymousFunction.valueParameters.projectionSourceValueAccessors()
        val seenNames = linkedSetOf<String>()
        items.forEach { item ->
            if (item.hasResolutionError()) return@forEach
            item.projectionNamesOrDiagnostic(sourceType, sourceFieldNames, sourceValues).forEach { result ->
                when (result) {
                    ProjectionItemResult.RequiresAlias -> reporter.reportOn(
                        item.source,
                        KronosProjectionDiagnostics.SELECT_ITEM_REQUIRES_ALIAS
                    )

                    is ProjectionItemResult.Named -> {
                        // The first item claims the name. Report the later item that overrides it.
                        if (!seenNames.add(result.name.asString())) {
                            reportProjectionOverrideOptIn(item)
                        }
                    }
                }
            }
        }
    }

    /**
     * Find ORDER BY references to generated projection properties that shadow source columns.
     * Only warn on accesses resolved to the active projection context, so a same-named property
     * from another receiver does not trigger the unsafe override opt-in.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkOrderByProjectionOverride(call: FirFunctionCall) {
        if (!call.isKronosOrderByCall()) return
        val model = call.contextProjectionModel() ?: return
        if (model.shadowedSourceNames.isEmpty()) return
        val lambda = call.argumentList.arguments.lastOrNull() as? FirAnonymousFunctionExpression ?: return
        val accesses = mutableListOf<FirPropertyAccessExpression>()
        lambda.anonymousFunction.dslBody?.accept(
            ContextProjectionAccessVisitor(
                model.contextClassId,
                model.shadowedSourceNames,
                accesses::add
            )
        )
        accesses.forEach { access -> reportProjectionOverrideOptIn(access) }
    }

    /**
     * Resolve the unsafe override marker and pass it to Kotlin's opt-in checker. Reusing the
     * language's checker allows either a local opt-in or an opted-in enclosing scope to satisfy the
     * requirement at the offending selection or reference.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun reportProjectionOverrideOptIn(item: FirStatement) {
        val marker = context.session.symbolProvider
            .getClassLikeSymbolByClassId(UnsafeProjectionOverrideAnnotationClassId)
            as? org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
            ?: return
        val experimentality = marker.loadExperimentalityForMarkerAnnotation(context.session)
            ?: return
        with(FirOptInUsageBaseChecker) {
            reportNotAcceptedExperimentalities(
            listOf(experimentality),
            item,
            item.source,
            false
            )
        }
    }

    /**
     * Check that a query used as a scalar operand produces one projected column and at most one
     * row. An ungrouped aggregate can guarantee the row bound on its own. Other queries require a
     * literal limit of one in the receiver chain.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkScalarSubqueryLimitUsage(call: FirFunctionCall) {
        call.scalarSubqueryCandidates().forEach { candidate ->
            if (candidate.hasResolutionError()) return@forEach
            if (!candidate.isKSelectableExpression()) return@forEach
            val projectionArity = candidate.scalarProjectionArity()
            if (projectionArity != null && projectionArity != 1) {
                reporter.reportOn(candidate.source, KronosProjectionDiagnostics.SCALAR_SUBQUERY_REQUIRES_SINGLE_COLUMN)
                return@forEach
            }
            if (!candidate.isAggregateScalarWithoutGroupBy() && !candidate.hasLimitOneInChain()) {
                reporter.reportOn(candidate.source, KronosProjectionDiagnostics.SCALAR_SUBQUERY_REQUIRES_LIMIT)
            }
        }
    }

    /**
     * Compare the membership or quantified operand width with the subquery projection width.
     * A tuple must contain multiple fields even when it would otherwise match a one-column result.
     * Only compare column counts when the subquery exposes a known shape.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkPredicateSubqueryShape(call: FirFunctionCall) {
        val candidate = call.predicateSubqueryCandidate() ?: return
        if (candidate.query.hasResolutionError()) return
        if (candidate.tupleArity == 1) {
            reporter.reportOn(
                candidate.left.source,
                KronosProjectionDiagnostics.ROW_VALUE_TUPLE_REQUIRES_MULTIPLE_FIELDS
            )
            return
        }

        val rightArity = candidate.query.scalarProjectionArity() ?: return
        if (candidate.leftArity != rightArity) {
            reporter.reportOn(
                candidate.query.source,
                KronosProjectionDiagnostics.PREDICATE_SUBQUERY_COLUMN_COUNT_MISMATCH
            )
        }
    }

    /**
     * Validate INSERT SELECT values against the target entity's insertable column order. Check
     * arity before comparing individual values by class ID so a missing value cannot shift the
     * type checks. Leave null literals and unresolved Kotlin expressions to their other checks.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkInsertSelectValueCount(call: FirFunctionCall) {
        val targetFieldTypes = call.insertTargetFieldTypes() ?: return
        val lambda = call.argumentList.arguments.lastOrNull() as? FirAnonymousFunctionExpression ?: return
        val returned = lambda.anonymousFunction.dslBody?.lastExpression()?.projectionExpression() ?: return
        if (returned.hasResolutionError()) return

        // A matrix has one target mapping per row. Never compare the number of rows
        // with the target width, even when those two counts happen to be equal.
        val rows = when (val shape = (returned as? FirExpression)?.insertRows()) {
            InsertRows.Invalid -> return // InsertRowsChecker owns structural diagnostics.
            is InsertRows.Matrix -> shape.rows
            else -> listOf(returned.collectionLiteralItemsOrNull() ?: return)
        }
        if (rows.first().size != targetFieldTypes.size) {
            reporter.reportOn(returned.source ?: call.source, KronosProjectionDiagnostics.INSERT_SELECT_VALUE_COUNT_MISMATCH)
            return
        }
        // All rows have equal width. Check cells individually to highlight the wrong
        // expression in a later row without duplicating a shape error on every row.
        for (row in rows) {
            for ((index, value) in row.withIndex()) {
                if (value.isNullLiteral()) continue
                val valueType = value.insertSelectValueType() ?: continue
                if (!valueType.hasSameClassId(targetFieldTypes[index])) {
                    reporter.reportOn(value.source ?: returned.source, KronosProjectionDiagnostics.INSERT_SELECT_VALUE_TYPE_MISMATCH)
                }
            }
        }
    }

    context(context: CheckerContext)
    private fun FirFunctionCall.insertTargetFieldTypes(): List<ConeKotlinType>? {
        val returnType = safeResolvedType() as? ConeClassLikeType ?: return null
        if (returnType.lookupTag.classId != InsertClauseClassId) return null

        val targetArgument = returnType.typeArguments.firstOrNull() as? ConeKotlinTypeProjection ?: return null
        return targetArgument.type.targetInsertableFieldTypes()
    }

    /**
     * Collect the resolved types of target columns in declaration traversal order. Skip relations,
     * ignored columns and identity primary keys because those properties do not consume a value
     * from the INSERT SELECT selector.
     */
    context(context: CheckerContext)
    private fun ConeKotlinType.targetInsertableFieldTypes(): List<ConeKotlinType>? {
        val classSymbol = toClassSymbol(context.session) ?: return null
        val fieldTypes = mutableListOf<ConeKotlinType>()
        classSymbol.processAllDeclarations(context.session, FirResolvePhase.STATUS) { symbol ->
            val property = (symbol as? FirPropertySymbol)?.fir ?: return@processAllDeclarations
            if (property.isTargetInsertableColumn()) {
                val propertyType = (property.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return@processAllDeclarations
                fieldTypes += propertyType
            }
        }
        return fieldTypes
    }

    context(context: CheckerContext)
    private fun FirProperty.isTargetInsertableColumn(): Boolean {
        if (!isKronosColumn(context.session)) return false
        return !isIdentityPrimaryKey()
    }

    context(context: CheckerContext)
    private fun FirProperty.isIdentityPrimaryKey(): Boolean {
        val primaryKey = getAnnotationByClassId(PrimaryKeyAnnotationClassId, context.session) ?: return false
        return primaryKey.getBooleanArgument(MappingAnnotations.primaryKeyIdentity) == true
    }

    /**
     * Return selectable expressions only in positions that use a scalar query. Sort directions
     * and aliases consume a receiver. Comparisons can place the scalar query on either side.
     */
    context(context: CheckerContext)
    private fun FirFunctionCall.scalarSubqueryCandidates(): List<FirExpression> {
        val name = calleeReference.name
        if (name in ScalarReceiverOnlyFunctionNames) {
            return receiverCandidates().filter { it.isKSelectableExpression() }
        }
        if (name in ScalarReceiverAndArgumentFunctionNames) {
            return receiverCandidates().filter { it.isKSelectableExpression() } +
                argumentList.arguments.filter { it.isKSelectableExpression() }
        }
        return emptyList()
    }

    /**
     * Normalize the two predicate call shapes to a query and an expected width. For membership,
     * the query is the receiver and the argument is either one field or a row-value tuple.
     * Quantified comparisons take a query argument and require a one-column result.
     */
    context(context: CheckerContext)
    private fun FirFunctionCall.predicateSubqueryCandidate(): PredicateSubqueryCandidate? {
        val name = calleeReference.name
        if (name == ContainsFunctionName) {
            val query = receiverCandidates().firstOrNull { it.isKSelectableExpression() } ?: return null
            val left = argumentList.arguments.firstOrNull() ?: return null
            val tupleArity = left.rowValueTupleArity()
            return PredicateSubqueryCandidate(
                left = left,
                query = query,
                leftArity = tupleArity ?: 1,
                tupleArity = tupleArity,
            )
        }

        val query = argumentList.arguments.firstOrNull { it.isKSelectableExpression() } ?: return null
        return PredicateSubqueryCandidate(
            left = this,
            query = query,
            leftArity = 1,
            tupleArity = null,
        )
    }

    private fun FirFunctionCall.receiverCandidates(): List<FirExpression> {
        return listOfNotNull(explicitReceiver, dispatchReceiver, extensionReceiver).distinct()
    }

    private fun FirExpression.rowValueTupleArity(): Int? {
        return collectionLiteralItemsOrNull()?.size
    }

    context(context: CheckerContext)
    private fun FirExpression.isKSelectableExpression(): Boolean {
        val type = safeResolvedType() as? ConeClassLikeType ?: return false
        return type.lookupTag.classId.isSelectableType()
    }

    /**
     * Walk query receivers to find a selectable call with a literal limit of one. Ignore
     * arguments of ordinary calls so an unrelated nested query cannot satisfy this row bound.
     */
    context(context: CheckerContext)
    private fun FirExpression.hasLimitOneInChain(): Boolean {
        val call = projectionStatementOrNull() as? FirFunctionCall ?: return false
        if (call.callable()?.callableId?.isQueryTake() == true &&
            call.receiverCandidates().any { it.isKSelectableExpression() } &&
            call.argumentList.arguments.firstOrNull()?.intLiteralValue() == 1
        ) {
            return true
        }

        return call.receiverCandidates().any { it.hasLimitOneInChain() }
    }

    context(context: CheckerContext)
    private fun FirExpression.scalarProjectionArity(): Int? {
        return (safeResolvedType() as? ConeClassLikeType)?.selectedFieldCount()
    }

    context(context: CheckerContext)
    private fun ConeClassLikeType.selectedFieldCount(): Int? {
        val selectedType = selectedTypeArgumentOrNull() ?: return null
        val selectedClassType = selectedType as? ConeClassLikeType ?: return null
        val projectionModel = KronosProjectionRegistry.find(context.session, selectedClassType.lookupTag.classId)
        return projectionModel?.fields?.size
    }

    context(context: CheckerContext)
    private fun FirExpression.isAggregateScalarWithoutGroupBy(): Boolean {
        if (hasCallInReceiverChain(SelectGroupByFunctionName)) return false
        val selectCall = findSelectCallInChain() ?: return false
        val item = selectCall.selectProjectionItems()?.singleOrNull() ?: return false
        return item.containsPlainAggregateCall()
    }

    private fun FirExpression.findSelectCallInChain(): FirFunctionCall? {
        val call = projectionStatementOrNull() as? FirFunctionCall ?: return null
        if (call.isKronosSelectCall()) return call
        return call.receiverCandidates().firstNotNullOfOrNull { it.findSelectCallInChain() }
    }

    private fun FirExpression.hasCallInReceiverChain(name: Name): Boolean {
        val call = projectionStatementOrNull() as? FirFunctionCall ?: return false
        return call.calleeReference.name == name || call.receiverCandidates().any { it.hasCallInReceiverChain(name) }
    }

    private fun FirFunctionCall.selectProjectionItems(): List<FirStatement>? {
        val lambda = argumentList.arguments.lastOrNull() as? FirAnonymousFunctionExpression ?: return null
        val returned = lambda.anonymousFunction.dslBody?.lastExpression()?.projectionExpression() ?: return null
        return returned.projectionItems()
    }

    /**
     * Look for an unwindowed aggregate inside a projection item, unwrapping collection
     * elements, receiver calls and arguments. Do not descend through an OVER call because it
     * changes the aggregate into a window expression that can produce multiple rows.
     */
    private fun FirStatement.containsPlainAggregateCall(): Boolean {
        return when (val statement = projectionStatementOrNull()) {
            is FirCollectionLiteral -> statement.argumentList.arguments.any { it.containsPlainAggregateCall() }
            is FirVarargArgumentsExpression -> statement.arguments.any { it.containsPlainAggregateCall() }
            is FirFunctionCall -> {
                if (statement.isSqlOver()) return false
                statement.isSqlAggregate() ||
                    statement.receiverCandidates().any { it.containsPlainAggregateCall() } ||
                    statement.argumentList.arguments.any { it.containsPlainAggregateCall() }
            }
            else -> false
        }
    }

    private fun FirStatement.hasResolutionError(): Boolean {
        val statement = projectionStatementOrNull() ?: return false
        if (statement is FirErrorExpression || statement is FirQualifiedErrorAccessExpression) return true
        val access = statement as? FirQualifiedAccessExpression ?: return false
        return access.calleeReference is FirErrorNamedReference ||
            access.calleeReference is FirResolvedErrorReference
    }

    private fun FirFunctionCall.isKronosSelectCall(): Boolean {
        val callableId = callable()?.callableId ?: return false
        // Diagnostics may run before or after the select call has been rewritten.
        return callableId in ProjectionSymbols.generatedHelpers || callableId.isProjectionEntryPoint()
    }

    private fun FirFunctionCall.isKronosOrderByCall(): Boolean {
        val callableId = callable()?.callableId ?: return false
        return callableId.callableName in SelectSortingFunctionNames && (
            callableId.classId == SelectClauseClassId || callableId.classId == JoinedSelectQueryClassId
        )
    }

    context(context: CheckerContext)
    private fun FirFunctionCall.contextProjectionModel(): KronosProjectionModel? {
        val receiverType = explicitReceiver?.safeResolvedType() as? ConeClassLikeType ?: return null
        val contextType = (receiverType.typeArguments.getOrNull(2) as? ConeKotlinTypeProjection)?.type
            as? ConeClassLikeType
            ?: return null
        return KronosProjectionRegistry.find(context.session, contextType.lookupTag.classId)
    }

    context(context: CheckerContext)
    private fun FirFunctionCall.selectSourceType(): ConeKotlinType? {
        val receiverType = explicitReceiver?.safeResolvedType() ?: return null
        val receiverClassType = receiverType as? ConeClassLikeType ?: return receiverType
        return receiverClassType.selectedTypeArgumentOrNull() ?: receiverType
    }

    /** A partially resolved IDE expression may legitimately have no type yet. */
    @OptIn(UnresolvedExpressionTypeAccess::class)
    private fun FirStatement.safeResolvedType(): ConeKotlinType? = (this as? FirExpression)?.coneTypeOrNull

    context(context: CheckerContext)
    private fun FirStatement.insertSelectValueType(): ConeKotlinType? {
        val statement = projectionStatementOrNull() ?: return null
        return when (statement) {
            is FirPropertyAccessExpression,
            is FirLiteralExpression -> statement.safeResolvedType()
            else -> null
        }
    }

    context(context: CheckerContext)
    private fun ConeKotlinType.sourceFieldNames(): Set<String> {
        val classSymbol = toClassSymbol(context.session) ?: return emptySet()
        val names = linkedSetOf<String>()
        classSymbol.processAllDeclarations(context.session, FirResolvePhase.STATUS) { symbol ->
            val property = (symbol as? FirPropertySymbol)?.fir ?: return@processAllDeclarations
            if (property.isKronosColumn(context.session)) names += property.name.asString()
        }
        return names
    }

    private fun FirStatement.projectionExpression(): FirStatement {
        return projectionStatementOrNull() ?: this
    }

    /**
     * Resolve the output names contributed by one selector item. A source row expands to all
     * its columns, an exclusion expands to the remaining columns, and a property contributes its
     * own name. Computed fields require a valid explicit alias to be addressable on the result type.
     */
    context(context: CheckerContext)
    private fun FirStatement.projectionNamesOrDiagnostic(
        sourceType: ConeKotlinType?,
        sourceFieldNames: Set<String>,
        sourceValues: ProjectionSourceValueAccessors
    ): List<ProjectionItemResult> {
        val statement = projectionStatementOrNull() ?: return listOf(ProjectionItemResult.RequiresAlias)

        val propertyAccess = statement as? FirPropertyAccessExpression
        if (propertyAccess != null) {
            if (
                sourceType != null && propertyAccess.isProjectionSourceValueAccess(
                    sourceType,
                    sourceValues,
                    propertyAccess.safeResolvedType()
                )
            ) {
                return sourceFieldNames.map { fieldName ->
                    ProjectionItemResult.Named(Name.identifier(fieldName), ProjectionItemOrigin.SourceField)
                }
            }
            return listOf(
                ProjectionItemResult.Named(propertyAccess.calleeReference.name, ProjectionItemOrigin.SourceField)
            )
        }

        val call = statement as? FirFunctionCall
        if (call != null && sourceType != null) {
            call.sourceMinusExcludedProjectionFieldNames(
                sourceType,
                sourceFieldNames,
                sourceValues
            ) { sourceMinusStatement -> sourceMinusStatement.safeResolvedType() }?.let { excludedNames ->
                return sourceFieldNames
                    .filterNot { it in excludedNames }
                    .map { fieldName ->
                        ProjectionItemResult.Named(Name.identifier(fieldName), ProjectionItemOrigin.SourceField)
                    }
            }
        }
        // Report computed items without a constant Kotlin identifier before building their fields.
        if (call != null && (call.calleeReference.name == SelectAliasFunctionNameIdentifier || call.isProjectionPair())) {
            val alias = call.argumentList.arguments.firstOrNull()?.stringLiteralValue()
            if (alias != null && GeneratedProjectionFieldIdentifierRegex.matches(alias)) {
                return listOf(ProjectionItemResult.Named(Name.identifier(alias), ProjectionItemOrigin.ExplicitAlias))
            }
        }

        val aliasLiteral = stringLiteralValue()
        if (aliasLiteral != null && GeneratedProjectionFieldIdentifierRegex.matches(aliasLiteral)) {
            return listOf(
                ProjectionItemResult.Named(Name.identifier(aliasLiteral), ProjectionItemOrigin.ExplicitAlias)
            )
        }

        return listOf(ProjectionItemResult.RequiresAlias)
    }

    private fun FirStatement.intLiteralValue(): Int? {
        val literal = projectionStatementOrNull() as? FirLiteralExpression ?: return null
        return when (val value = literal.value) {
            is Int -> value
            is Number -> value.toInt()
            else -> null
        }
    }

    private fun FirStatement.isNullLiteral(): Boolean {
        val literal = projectionStatementOrNull() as? FirLiteralExpression ?: return false
        return literal.value == null
    }

    private fun ConeKotlinType.hasSameClassId(other: ConeKotlinType): Boolean {
        val left = this as? ConeClassLikeType ?: return true
        val right = other as? ConeClassLikeType ?: return true
        return left.lookupTag.classId == right.lookupTag.classId
    }

}

private class ContextProjectionAccessVisitor(
    private val contextClassId: org.jetbrains.kotlin.name.ClassId,
    private val shadowedNames: Set<Name>,
    private val report: (FirPropertyAccessExpression) -> Unit
) : FirDefaultVisitorVoid() {
    override fun visitElement(element: FirElement) {
        element.acceptChildren(this)
    }

    /**
     * Report a shadowed field only when the access resolves to the generated projection
     * context. Keep visiting receivers and children so a shadowed access inside a larger expression
     * also gets checked.
     */
    override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
        val symbol = (propertyAccessExpression.calleeReference as? FirResolvedNamedReference)
            ?.resolvedSymbol as? FirPropertySymbol
        if (
            symbol?.callableId?.classId == contextClassId &&
            propertyAccessExpression.calleeReference.name in shadowedNames
        ) {
            report(propertyAccessExpression)
        }
        propertyAccessExpression.acceptChildren(this)
    }
}

private sealed interface ProjectionItemResult {
    data object RequiresAlias : ProjectionItemResult

    data class Named(val name: Name, val origin: ProjectionItemOrigin) : ProjectionItemResult
}

private enum class ProjectionItemOrigin {
    SourceField,
    ExplicitAlias
}

private data class PredicateSubqueryCandidate(
    val left: FirExpression,
    val query: FirExpression,
    val leftArity: Int,
    val tupleArity: Int?,
)
