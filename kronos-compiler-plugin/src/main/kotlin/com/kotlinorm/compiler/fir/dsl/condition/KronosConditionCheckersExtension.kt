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

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.dsl.RowBindings
import com.kotlinorm.compiler.fir.transformers.FirSqlTransformer
import com.kotlinorm.compiler.fir.utils.hasCompiledDslBody
import com.kotlinorm.compiler.fir.dsl.hasRowCondition
import com.kotlinorm.compiler.fir.dsl.function.SqlFunctionChecker
import com.kotlinorm.compiler.fir.dsl.function.sqlFunctionKind
import com.kotlinorm.compiler.fir.dsl.insert.InsertRowsChecker
import com.kotlinorm.compiler.fir.utils.effectiveReceiver
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.callbackCandidates
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.isConditionCallback
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.isBooleanNot
import com.kotlinorm.compiler.fir.utils.receiverClassId
import com.kotlinorm.compiler.utils.FunctionKind
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.DslReceiverClassIds
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinValueOperand
import com.kotlinorm.compiler.utils.PredicateGate
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import com.kotlinorm.compiler.utils.isWriteFilter
import com.kotlinorm.compiler.utils.isOrmOperation
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirCheckedSafeCallSubject
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.types.isBooleanOrNullableBoolean
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.name.CallableId

/**
 * Registers condition diagnostics that must be visible in FIR and the IDE.
 */
class KronosConditionCheckersExtension(session: FirSession) : FirAdditionalCheckersExtension(session) {
    override val declarationCheckers: DeclarationCheckers = object : DeclarationCheckers() {
        override val anonymousFunctionCheckers = setOf(InsertRowsChecker)
    }

    override val expressionCheckers: ExpressionCheckers = object : ExpressionCheckers() {
        override val functionCallCheckers: Set<FirFunctionCallChecker> = setOf(KronosConditionSourceChecker, SqlFunctionChecker)
    }
}

/** A property of a captured entity is ambiguous in SQL unless explicitly bound as a Kotlin value.
 * Check the original callback so generated calls cannot hide its source references.
 */
private object KronosConditionSourceChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    /**
     * Check entity where predicates at their declaration, even if the caller saves the filtered
     * rows and performs the mutation later. Query-only where overloads remain independent.
     */
    @OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val operation = expression.callable()?.callableId ?: return
        if (!operation.isOrmOperation()) return
        val write = operation.isWriteFilter(expression.resolvedType.classId)
        for (argument in expression.argumentList.arguments) {
            // Follow stored callbacks for mutations without checking unrelated source aliases.
            for ((lambda, reusable) in argument.callbackCandidates()) {
                if (!lambda.isConditionCallback()) continue
                checkPredicate(lambda, operation, write, reusable)
            }
        }
    }

    /**
     * Check mutation safety even for stored predicates. Generic callers may postpone receiver
     * inference beyond call refinement, so complete pending CLI bodies only after diagnostics.
     */
    @OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkPredicate(lambda: FirAnonymousFunction, operation: CallableId, write: Boolean, reusable: Boolean) {
        if (write) checkWritePredicates(lambda)
        if (!reusable) checkConditionLambda(lambda)
        if (lambda.hasCompiledDslBody) return
        if (context.session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return
        FirSqlTransformer(FirRuntimeCalls(context.session)).completePredicate(lambda, reusable, operation)
    }

    /** Inspect every predicate statement, including explicit and implicit callback returns. */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkWritePredicates(lambda: FirAnonymousFunction) {
        val row = lambda.valueParameters.singleOrNull()?.symbol ?: return
        for (statement in lambda.dslBody?.statements.orEmpty()) {
            if (statement is FirExpression) checkWriteOperand(statement, row)
        }
    }

    /**
     * A user extension such as `it.age.gt(18)` can look like a SQL comparison while
     * executing only against the placeholder row. Inspect both logical operands and
     * report the offending call, leaving unrelated Kotlin computations untouched.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkWriteOperand(value: FirExpression, row: FirVariableSymbol<*>) {
        when (value) {
            is FirBooleanOperatorExpression -> {
                checkWriteOperand(value.leftOperand, row)
                checkWriteOperand(value.rightOperand, row)
            }
            // Branch results contribute SQL even when a captured value selects the branch.
            is FirWhenExpression -> value.branches.forEach { branch ->
                for (statement in branch.result.statements) {
                    if (statement is FirExpression) checkWriteOperand(statement, row)
                }
            }
            is FirReturnExpression -> checkWriteOperand(value.result, row)
            is FirFunctionCall -> checkWriteCall(value, row)
            else -> Unit
        }
    }

    /** Inspect the SQL operand of negation and dynamic gates without visiting the Kotlin gate argument. */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkWriteCall(call: FirFunctionCall, row: FirVariableSymbol<*>) {
        val id = call.callable()?.callableId ?: return
        if (id.isBooleanNot() || PredicateGate.resolve(id) != null) {
            call.explicitReceiver?.let { checkWriteOperand(it, row) }
        } else if (call.isUntranslatedComparison(row)) {
            reporter.reportOn(call.source, KronosConditionDiagnostics.IGNORED_WRITE_CONDITION)
        }
    }

    /**
     * Reject application predicates on a row field regardless of spelling. Only resolved
     * calls in predicate position qualify. A Kotlin helper producing a comparison parameter
     * is legal and is never visited as a standalone predicate.
     */
    @OptIn(UnresolvedExpressionTypeAccess::class)
    private fun FirFunctionCall.isUntranslatedComparison(row: FirVariableSymbol<*>): Boolean {
        val id = callable()?.callableId ?: return false
        if (!resolvedType.isBooleanOrNullableBoolean || id.classId == KTableForConditionClassId) return false
        // Standard operators and registered functions have dedicated SQL resolvers.
        if (id.packageName in predicatePackages || sqlFunctionKind() != FunctionKind.OTHER) return false
        val receiver = explicitReceiver as? FirPropertyAccessExpression
        if (receiver?.receiverExpression()?.rootVariableSymbol() == row) return true
        return argumentList.arguments.any { it.receiverExpression()?.rootVariableSymbol() == row }
    }

    private val predicatePackages = setOf(KotlinStdlib.root, KotlinStdlib.collections, KotlinStdlib.ranges, KotlinStdlib.text)

    /**
     * Collect the row and correlated outer sources before visiting the original callback. Nested
     * scopes contribute their own parameters separately so the visitor can check exact symbols.
     */
    @OptIn(SymbolInternals::class)
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkConditionLambda(lambda: FirAnonymousFunction) {
        val sourceSymbols = linkedSetOf<FirValueParameterSymbol>()
        sourceSymbols += lambda.valueParameters.map { it.symbol }
        sourceSymbols += context.containingDeclarations
            .asSequence()
            .filterIsInstance<FirAnonymousFunctionSymbol>()
            .map { it.fir }
            .filter { it.isSourceDslLambda() }
            .flatMap { it.valueParameters }
            .map { it.symbol }
            .toList()
        lambda.dslBody?.accept(
            ConditionSourceVisitor(context.session, sourceSymbols) { access ->
                reporter.reportOn(
                    access.source,
                    KronosConditionDiagnostics.UNREGISTERED_CONDITION_SOURCE
                )
            }
        )
    }

    private fun FirAnonymousFunction.isSourceDslLambda(): Boolean {
        val receiver = receiverClassId() ?: return false
        return receiver in DslReceiverClassIds || receiver.isJoinSourceClassId()
    }

    private class ConditionSourceVisitor(
        private val session: FirSession,
        private val sourceSymbols: Set<FirValueParameterSymbol>,
        private val report: (FirPropertyAccessExpression) -> Unit,
    ) : FirDefaultVisitorVoid() {
        override fun visitElement(element: FirElement) {
            element.acceptChildren(this)
        }

        override fun visitAnonymousFunctionExpression(anonymousFunctionExpression: FirAnonymousFunctionExpression) {
            if (anonymousFunctionExpression.anonymousFunction.isSourceDslLambda()) return
            anonymousFunctionExpression.acceptChildren(this)
        }

        /**
         * Traverse both ordinary calls and DSL gates. The gate's test is evaluated by Kotlin,
         * so only the SQL receiver participates in source-column validation.
         */
        override fun visitFunctionCall(functionCall: FirFunctionCall) {
            // The gate argument is evaluated by Kotlin. Only the guarded receiver belongs to SQL.
            if (PredicateGate.resolve(functionCall.callable()?.callableId) == null) {
                functionCall.acceptChildren(this)
                return
            }

            listOfNotNull(functionCall.explicitReceiver, functionCall.extensionReceiver)
                .distinct()
                .forEach { receiver -> receiver.accept(this) }
        }

        /** Captured tests choose a Kotlin branch. Only SQL CASE guards require registered column owners. */
        override fun visitWhenExpression(whenExpression: FirWhenExpression) {
            val sql = whenExpression.hasRowCondition(RowBindings(sourceSymbols.toList(), isConflict = false))
            if (sql) whenExpression.subjectVariable?.initializer?.accept(this)
            for (branch in whenExpression.branches) {
                if (sql) branch.condition.accept(this)
                branch.result.accept(this)
            }
        }

        /**
         * Verify that a KPojo property's root belongs to this query or an enclosing query.
         * An explicit .value escape allows a captured entity property to become a parameter.
         */
        @OptIn(SymbolInternals::class)
        override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
            // captured.id.value deliberately binds a parameter from outside the query.
            if (propertyAccessExpression.callable()?.callableId == KotlinValueOperand) return

            val property = propertyAccessExpression.callable() as? FirPropertySymbol
            val ownerType = property?.fir?.dispatchReceiverType
            if (ownerType?.isKPojoLikeType(session) == true) {
                val root = propertyAccessExpression.receiverExpression()?.rootVariableSymbol()
                if (root !is FirValueParameterSymbol || root !in sourceSymbols) {
                    report(propertyAccessExpression)
                    return
                }
            }

            propertyAccessExpression.acceptChildren(this)
        }
    }
}

private fun FirExpression.receiverExpression(): FirExpression? = when (this) {
    is FirPropertyAccessExpression -> effectiveReceiver()
    else -> null
}

private fun FirExpression.rootVariableSymbol(): FirVariableSymbol<*>? = when (this) {
    is FirPropertyAccessExpression -> receiverExpression()?.rootVariableSymbol()
        ?: (callable() as? FirVariableSymbol<*>)
    is FirSmartCastExpression -> originalExpression.rootVariableSymbol()
    is FirWrappedExpression -> expression.rootVariableSymbol()
    is FirCheckedSafeCallSubject -> originalReceiverRef.value.rootVariableSymbol()
    // In a chained safe call, the previous safe call is the receiver of the next one.
    is FirSafeCallExpression -> receiver.rootVariableSymbol()
    else -> null
}
