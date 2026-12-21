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

package com.kotlinorm.compiler.fir.utils

import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.Name


internal fun FirBlock.lastExpression(): FirStatement? {
    val statement = statements.lastOrNull() ?: return null
    return (statement as? FirReturnExpression)?.result ?: statement
}

/**
 * Peel off return, block and argument wrappers to reach the selected expression. Follow only
 * the last statement of each block because earlier statements do not name output fields. An empty
 * block has no selection.
 */
internal fun FirStatement.projectionStatementOrNull(): FirStatement? {
    var statement = this
    while (true) {
        statement = when (statement) {
            is FirReturnExpression -> statement.result
            is FirBlock -> statement.lastExpression() ?: return null
            is FirWrappedExpression -> statement.expression
            else -> return statement
        }
    }
}

internal fun FirStatement.projectionItems(): List<FirStatement> {
    val statement = projectionStatementOrNull() ?: return emptyList()
    statement.projectionCollectionItemsOrNull()?.let { return it }
    return listOf(statement)
}

internal fun FirStatement.collectionLiteralItemsOrNull(): List<FirStatement>? {
    val statement = projectionStatementOrNull() ?: return null
    return statement.projectionCollectionItemsOrNull()
}

/**
 * A projection and its SQL lowering must agree on which calls introduce a field list.
 * For example, names[0] is a single value and must not expose 0 as a selected column.
 * Kotlin may pack varargs into one FIR argument after overload resolution.
 */
private fun FirStatement.projectionCollectionItemsOrNull(): List<FirStatement>? {
    val expression = this as? FirExpression ?: return null
    val arguments = expression.projectionArguments() ?: return null
    return (arguments.singleOrNull() as? FirVarargArgumentsExpression)?.arguments ?: arguments
}

internal fun FirStatement.stringLiteralValue(): String? {
    val literal = projectionStatementOrNull() as? FirLiteralExpression ?: return null
    return literal.value as? String
}

internal data class ProjectionSourceValueAccessors(
    val names: Set<Name>,
    val symbols: Set<FirValueParameterSymbol>
)

internal fun List<FirValueParameter>.projectionSourceValueAccessors(): ProjectionSourceValueAccessors {
    val names = mapTo(linkedSetOf()) { it.name }.apply {
        if (isEmpty()) add(ProjectionSymbols.implicitRow)
    }
    val symbols = mapTo(linkedSetOf()) { it.symbol }
    return ProjectionSourceValueAccessors(names, symbols)
}

internal fun ConeKotlinType?.hasSameClassIdAs(other: ConeKotlinType): Boolean {
    val thisClass = this as? ConeClassLikeType ?: return false
    val otherClass = other as? ConeClassLikeType ?: return false
    return thisClass.lookupTag.classId == otherClass.lookupTag.classId
}

@OptIn(UnresolvedExpressionTypeAccess::class, SymbolInternals::class)
internal fun FirPropertyAccessExpression.resolvedProjectionAccessType(): ConeKotlinType? {
    coneTypeOrNull?.let { return it }
    val symbol = (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirVariableSymbol<*>
    return (symbol?.fir?.returnTypeRef as? FirResolvedTypeRef)?.coneType
}

internal fun FirPropertyAccessExpression.isProjectionSourceValueParameter(
    sourceValues: ProjectionSourceValueAccessors
): Boolean {
    val symbol = (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol
    if (symbol == null) return calleeReference.name in sourceValues.names
    return symbol is FirValueParameterSymbol &&
        (sourceValues.symbols.isEmpty() || symbol in sourceValues.symbols)
}

internal fun FirPropertyAccessExpression.isProjectionSourceValueAccess(
    sourceType: ConeKotlinType,
    sourceValues: ProjectionSourceValueAccessors,
    resolvedType: ConeKotlinType?
): Boolean {
    if (!isProjectionSourceValueParameter(sourceValues)) return false
    return (resolvedType ?: resolvedProjectionAccessType())?.hasSameClassIdAs(sourceType) != false
}

/**
 * Resolve an exclusion to column names from the source projection. Recurse into a
 * collection literal and require every item to be recognizable. Return an empty set for a
 * recognized source property that is outside the selectable column set.
 */
internal fun FirStatement.excludedProjectionSourceFieldNames(
    sourceType: ConeKotlinType,
    sourceFieldNames: Set<String>,
    sourceValues: ProjectionSourceValueAccessors,
    resolvedType: (FirStatement) -> ConeKotlinType?
): Set<String>? {
    val statement = projectionStatementOrNull() ?: return null
    statement.collectionLiteralItemsOrNull()?.let { items ->
        val excludedNames = linkedSetOf<String>()
        items.forEach { item ->
            excludedNames += item.excludedProjectionSourceFieldNames(
                sourceType,
                sourceFieldNames,
                sourceValues,
                resolvedType
            ) ?: return null
        }
        return excludedNames
    }
    val propertyName = when (statement) {
        is FirPropertyAccessExpression -> statement.sourcePropertyName(sourceType, sourceValues, resolvedType)
        is FirCallableReferenceAccess -> statement.sourcePropertyName(sourceType)
        else -> null
    } ?: return null
    return if (propertyName in sourceFieldNames) setOf(propertyName) else emptySet()
}

/**
 * Identify a property to exclude by its resolved source declaration or by its row receiver.
 * Checking the row receiver also works during early projection inference when a property's
 * resolved symbol or type is not available yet.
 */
private fun FirPropertyAccessExpression.sourcePropertyName(
    sourceType: ConeKotlinType,
    sourceValues: ProjectionSourceValueAccessors,
    resolvedType: (FirStatement) -> ConeKotlinType?
): String? =
    resolvedSourcePropertyName(sourceType, calleeReference.name)
        ?: calleeReference.name.asString().takeIf {
            listOfNotNull(explicitReceiver, extensionReceiver, dispatchReceiver)
                .filterIsInstance<FirStatement>()
                .any { receiver ->
                    val sourceAccess = receiver.projectionStatementOrNull() as? FirPropertyAccessExpression
                    sourceAccess?.isProjectionSourceValueAccess(
                        sourceType,
                        sourceValues,
                        resolvedType(sourceAccess)
                    ) == true
                }
        }

private fun FirCallableReferenceAccess.sourcePropertyName(sourceType: ConeKotlinType): String? =
    resolvedSourcePropertyName(sourceType, calleeReference.name)

private fun org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression.resolvedSourcePropertyName(
    sourceType: ConeKotlinType,
    name: Name
): String? {
    val sourceClassId = (sourceType as? ConeClassLikeType)?.lookupTag?.classId ?: return null
    val symbol = (calleeReference as? FirResolvedNamedReference)?.resolvedSymbol as? FirPropertySymbol
        ?: return null
    return name.asString().takeIf { symbol.callableId?.classId == sourceClassId }
}

/**
 * Read a source-row subtraction as column exclusions. Collect exclusions already applied by
 * the receiver, then resolve each operand of the outer subtraction against the same source.
 * Stop if any operand fails validation so a partial exclusion cannot change the projection.
 */
internal fun FirFunctionCall.sourceMinusExcludedProjectionFieldNames(
    sourceType: ConeKotlinType,
    sourceFieldNames: Set<String>,
    sourceValues: ProjectionSourceValueAccessors,
    resolvedType: (FirStatement) -> ConeKotlinType?
): Set<String>? {
    if (calleeReference.name != ProjectionSymbols.excludeColumns) return null
    val match = sourceMinusReceiverMatch(sourceType, sourceFieldNames, sourceValues, resolvedType)
        ?: return null
    val excludedNames = match.excludedNames
    sourceMinusExcludedOperands(match.receiver, sourceType, sourceValues, resolvedType).forEach { argument ->
        val names = argument.excludedProjectionSourceFieldNames(
            sourceType,
            sourceFieldNames,
            sourceValues,
            resolvedType
        )
        excludedNames += names ?: return null
    }
    return excludedNames
}

/**
 * Find the source row in the subtraction call's receiver slots. A direct source access starts
 * with no exclusions. A nested subtraction carries its accumulated exclusions so an expression
 * such as row minus row.id minus row.name is processed from the inside out.
 */
private fun FirFunctionCall.sourceMinusReceiverMatch(
    sourceType: ConeKotlinType,
    sourceFieldNames: Set<String>,
    sourceValues: ProjectionSourceValueAccessors,
    resolvedType: (FirStatement) -> ConeKotlinType?
): SourceMinusReceiverMatch? {
    return sourceMinusReceiverCandidates().firstNotNullOfOrNull { candidate ->
        when (val receiver = candidate.projectionStatementOrNull()) {
            is FirPropertyAccessExpression -> {
                if (!receiver.isProjectionSourceValueAccess(sourceType, sourceValues, resolvedType(receiver))) {
                    null
                } else {
                    SourceMinusReceiverMatch(candidate, linkedSetOf())
                }
            }

            is FirFunctionCall -> receiver.sourceMinusExcludedProjectionFieldNames(
                sourceType,
                sourceFieldNames,
                sourceValues,
                resolvedType
            )?.toCollection(linkedSetOf())?.let { excludedNames ->
                SourceMinusReceiverMatch(candidate, excludedNames)
            }

            else -> null
        }
    }
}

private fun FirFunctionCall.sourceMinusReceiverCandidates(): List<FirStatement> =
    listOfNotNull(explicitReceiver, extensionReceiver, dispatchReceiver)
        .filterIsInstance<FirStatement>()

/**
 * Identify the subtraction operands that may name excluded columns. Omit the matched source
 * receiver, the implicit DSL receiver, and duplicate row values represented in another FIR
 * receiver slot.
 */
private fun FirFunctionCall.sourceMinusExcludedOperands(
    sourceReceiver: FirStatement,
    sourceType: ConeKotlinType,
    sourceValues: ProjectionSourceValueAccessors,
    resolvedType: (FirStatement) -> ConeKotlinType?
): List<FirStatement> {
    val receiverStatement = sourceReceiver.projectionStatementOrNull()
    // A receiver can be represented both directly and by a FIR wrapper around the same node.
    return (argumentList.arguments + sourceMinusReceiverCandidates()).filter { candidate ->
        if (candidate === sourceReceiver || candidate.projectionStatementOrNull() === receiverStatement) {
            return@filter false
        }
        if (candidate.projectionStatementOrNull() is FirThisReceiverExpression) return@filter false
        val propertyAccess = candidate.projectionStatementOrNull() as? FirPropertyAccessExpression
        val resolvedAccessType = propertyAccess?.let(resolvedType)
        val isSourceValue = propertyAccess?.isProjectionSourceValueAccess(
            sourceType,
            sourceValues,
            resolvedAccessType
        ) == true || propertyAccess?.let { access ->
            access.calleeReference.name in sourceValues.names &&
                (resolvedAccessType ?: access.resolvedProjectionAccessType())?.hasSameClassIdAs(sourceType) != false
        } == true
        !isSourceValue
    }
}

private data class SourceMinusReceiverMatch(
    val receiver: FirStatement,
    val excludedNames: LinkedHashSet<String>
)

/** Only the standard Kotlin pair builder can stand in for an explicit projection alias. */
internal fun FirFunctionCall.isProjectionPair(): Boolean =
    callable()?.callableId == ProjectionSymbols.pairBuilder
