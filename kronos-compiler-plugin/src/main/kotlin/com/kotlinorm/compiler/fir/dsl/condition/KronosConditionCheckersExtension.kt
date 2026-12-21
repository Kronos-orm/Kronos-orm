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

import com.kotlinorm.compiler.fir.dsl.function.SqlFunctionChecker
import com.kotlinorm.compiler.fir.dsl.insert.InsertRowsChecker
import com.kotlinorm.compiler.fir.utils.effectiveReceiver
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.directLambda
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.isConditionCallback
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.receiverClassId
import com.kotlinorm.compiler.utils.ComparisonProperty
import com.kotlinorm.compiler.utils.DslReceiverClassIds
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinValueOperand
import com.kotlinorm.compiler.utils.PredicateGate
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import com.kotlinorm.compiler.utils.isMutationWhere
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
import org.jetbrains.kotlin.fir.expressions.FirCheckedSafeCallSubject
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid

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
     * Validate source symbols in each resolved ORM condition callback. Detect a write with a single
     * unrecognized comparison separately, since dropping it can leave the mutation unfiltered.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val operation = expression.callable()?.callableId ?: return
        if (!operation.isOrmOperation()) return
        val arguments = expression.argumentList.arguments
        for (argument in arguments) {
            val lambda = argument.directLambda() ?: continue
            if (!lambda.isConditionCallback()) continue
            if (operation.isMutationWhere() && arguments.size == 1) {
                lambda.untranslatedComparison()?.let {
                    reporter.reportOn(it.source, KronosConditionDiagnostics.IGNORED_WRITE_CONDITION)
                }
            }
            checkConditionLambda(lambda)
        }
    }

    /**
     * In a write predicate such as filter { it.age.gt(18) }, gt may be an application extension.
     * If it is the only statement, dropping it would leave the mutation without a WHERE clause.
     * Restrict the diagnostic to direct row fields so local Kotlin comparisons stay legal.
     */
    private fun FirAnonymousFunction.untranslatedComparison(): FirFunctionCall? {
        val body = dslBody ?: return null
        if (body.statements.size != 1) return null
        val call = body.lastExpression() as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        if (id.classId == KTableForConditionClassId || !ComparisonProperty.matches(id.callableName)) return null
        if (call.argumentList.arguments.size != 1) return null
        val field = call.explicitReceiver as? FirPropertyAccessExpression ?: return null
        val row = field.explicitReceiver as? FirPropertyAccessExpression ?: return null
        return call.takeIf { valueParameters.any { it.symbol == row.callable() } }
    }

    /**
     * Collect the row and correlated outer sources before visiting the original callback. Nested
     * scopes contribute their own parameters separately so the visitor can check exact symbols.
     */
    @OptIn(SymbolInternals::class)
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkConditionLambda(lambda: FirAnonymousFunction) {
        val sourceSymbols = linkedSetOf<FirVariableSymbol<*>>()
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
        private val sourceSymbols: Set<FirVariableSymbol<*>>,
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

        override fun visitWhenExpression(whenExpression: FirWhenExpression) {
            whenExpression.branches.forEach { branch -> branch.result.accept(this) }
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
                if (root == null || root !in sourceSymbols) {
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
