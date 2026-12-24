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

import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.SelectSortingFunctionNames
import com.kotlinorm.compiler.utils.UnsafeProjectionOverrideAnnotationClassId
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirOptInUsageBaseChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirOptInUsageBaseChecker.loadExperimentalityForMarkerAnnotation
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Require the same opt-in for duplicate SELECT labels and sorting by a shadowed property.
 * For example, selecting length(it.name).alias("name") shadows the original name in ORDER BY.
 * Only the generated context changes meaning. An explicit reference to the source stays valid.
 */
@OptIn(SymbolInternals::class)
internal object ProjectionOverrideChecker {
    /**
     * Find ORDER BY references to generated projection properties that shadow source columns.
     * Only warn on accesses resolved to the active projection context, so a same-named property
     * from another receiver does not trigger the unsafe override opt-in.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    fun checkOrderBy(call: FirFunctionCall) {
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
        accesses.forEach { access -> reportOverride(access) }
    }

    /**
     * Resolve the unsafe override marker and pass it to Kotlin's opt-in checker. Reusing the
     * language's checker allows either a local opt-in or an opted-in enclosing scope to satisfy the
     * requirement at the offending selection or reference.
     */
    context(context: CheckerContext, reporter: DiagnosticReporter)
    fun reportOverride(item: FirStatement) {
        val marker = context.session.symbolProvider
            .getClassLikeSymbolByClassId(UnsafeProjectionOverrideAnnotationClassId)
            as? FirRegularClassSymbol
            ?: return
        val experimentality = marker.loadExperimentalityForMarkerAnnotation(context.session)
            ?: return
        with(FirOptInUsageBaseChecker) {
            reportNotAcceptedExperimentalities(listOf(experimentality), item, item.source, false)
        }
    }

    private fun FirFunctionCall.isKronosOrderByCall(): Boolean {
        val callableId = callable()?.callableId ?: return false
        return callableId.callableName in SelectSortingFunctionNames && (
            callableId.classId == SelectClauseClassId || callableId.classId == JoinedSelectQueryClassId
        )
    }

    /** Both query classes expose the generated sorting context as their third type argument. */
    @OptIn(UnresolvedExpressionTypeAccess::class)
    context(context: CheckerContext)
    private fun FirFunctionCall.contextProjectionModel(): KronosProjectionModel? {
        val receiverType = explicitReceiver?.coneTypeOrNull as? ConeClassLikeType ?: return null
        val contextType = (receiverType.typeArguments.getOrNull(2) as? ConeKotlinTypeProjection)?.type
            as? ConeClassLikeType
            ?: return null
        return KronosProjectionRegistry.find(context.session, contextType.lookupTag.classId)
    }

    private class ContextProjectionAccessVisitor(
        private val contextClassId: ClassId,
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
}
