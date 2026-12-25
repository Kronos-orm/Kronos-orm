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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.fir.dsl.qualifiedColumn
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.utils.ScalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.accessForProperty
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.isProjectionPair
import com.kotlinorm.compiler.fir.utils.effectiveReceiver
import com.kotlinorm.compiler.fir.utils.isSelectableQuery
import com.kotlinorm.compiler.fir.utils.resolvedCollectionArguments
import com.kotlinorm.compiler.fir.utils.scalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.stringLiteralValue
import com.kotlinorm.compiler.fir.utils.withoutCasts
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.KronosFunctionExprClassId
import com.kotlinorm.compiler.utils.SelectAliasFunctionNameIdentifier
import com.kotlinorm.compiler.utils.SortAscendingFunctionName
import com.kotlinorm.compiler.utils.SortDescendingFunctionName
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Recognize operands shared by selection, ordering and references. For example, User::id
 * uses the current row when its entity matches the callback's row parameter.
 */
internal class FirReadOperandResolver(
    private val scalar: FirScalarExpressionResolver,
    private val row: FirValueParameter?
) {
    private val calls get() = scalar.calls

    /**
     * Flatten statically known selector collections in source order. A selector callback
     * can return a single item, a bracket list, or nested Kotlin collection factories.
     * Keep unrecognized expressions whole so an ordinary lookup or a user factory with
     * a matching name cannot be mistaken for a group of projected fields.
     */
    fun items(expression: FirExpression): List<FirExpression> {
        val items = mutableListOf<FirExpression>()
        collectItems(expression, items)
        return items
    }

    /**
     * Append each resolved item once, including fixed arguments before a vararg.
     * A block remains intact since it can contain unrelated Kotlin statements
     * that need to run before the selector expression.
     */
    private fun collectItems(expression: FirExpression, into: MutableList<FirExpression>) {
        val item = expression.withoutCasts()
        val wrapped = when (item) {
            is FirWrappedExpression -> item.expression
            is FirSmartCastExpression -> item.originalExpression
            else -> null
        }
        if (wrapped != null) {
            collectItems(wrapped, into)
            return
        }
        val nested = item.resolvedCollectionArguments(readScopes, includeKronosFactories = true)
        if (nested == null) into.add(item) else nested.forEach { collectItems(it, into) }
    }

    /**
     * Resolve the label syntax from the select DSL, a function expression,
     * a scalar subquery, or Kotlin's standard pair builder. Query overrides are
     * accepted when the receiver resolves to a selectable query.
     */
    fun alias(value: FirExpression): FirFunctionCall? {
        val call = value as? FirFunctionCall ?: return null
        if (call.isProjectionPair()) return call
        val id = call.callable()?.callableId ?: return null
        if (id.callableName != SelectAliasFunctionNameIdentifier) return null
        // Restrict fallback matching to a query member, excluding unrelated extensions.
        val owner = id.classId ?: return null
        if (owner in aliasOwners) return call
        return call.takeIf { it.extensionReceiver == null && operand(it)?.let(::query) != null }
    }

    /** Get the value at the call site before considering implicit scope receivers. */
    fun operand(call: FirFunctionCall): FirExpression? =
        call.effectiveReceiver()

    /**
     * Match the entity-returning minus overload. Arithmetic subtraction resolves
     * to a scalar type and continues through normal SQL expression lowering.
     */
    fun columnExclusion(expression: FirExpression): FirFunctionCall? {
        val call = expression as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        if (id.classId !in tableScopes || id.callableName != OperatorNameConventions.MINUS) return null
        return call.takeIf { it.resolvedType.isKPojoLikeType(calls.session) }
    }

    /**
     * Resolve the right side of one row subtraction in source order. Reject the entire
     * exclusion when any item is not a property, since a partial list would leak columns.
     */
    fun excludedColumns(minus: FirFunctionCall): List<String>? {
        val argument = minus.argumentList.arguments.singleOrNull() ?: return null
        return items(argument).map { item ->
            // Both row.id and User::id identify the same property in entity metadata.
            val property = when (item) {
                is FirCallableReferenceAccess -> item.callable()
                is FirPropertyAccessExpression -> item.callable()
                else -> null
            } as? FirPropertySymbol ?: return null
            property.name.asString()
        }
    }

    /** Match a sort DSL member so ordinary Kotlin calls with similar names stay intact. */
    fun sortDirection(expression: FirExpression): FirFunctionCall? {
        val call = expression as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        return call.takeIf { id.classId in tableScopes && id.callableName in sortDirections }
    }

    /** Bound references use their actual model. Unbound references can bind to the callback row. */
    fun referenceOwner(ref: FirCallableReferenceAccess, property: FirPropertySymbol): FirExpression? =
        when (val receiver = ref.explicitReceiver) {
            is FirResolvedQualifier -> row?.accessForProperty(ref, property)
            else -> receiver?.takeIf { it.resolvedType.isKPojoLikeType(calls.session) }
        }

    fun isRow(expression: FirExpression): Boolean =
        expression is FirPropertyAccessExpression && scalar.rows.contains(expression)

    /** A selector can name a captured source row of the same model instead of its callback parameter. */
    fun isWholeSource(expression: FirExpression): Boolean {
        if (isRow(expression)) return true
        val type = capturedModelType(expression) ?: return false
        val sourceType = row?.symbol?.resolvedReturnType?.fullyExpandedType(calls.session) as? ConeClassLikeType
        return type.lookupTag.classId == sourceType?.lookupTag?.classId
    }

    /** Captured models must be non-null entities independent of the active callback's row. */
    private fun capturedModelType(owner: FirExpression): ConeClassLikeType? {
        if (owner !is FirPropertyAccessExpression && owner !is FirThisReceiverExpression) return null
        val type = owner.resolvedType.fullyExpandedType(calls.session) as? ConeClassLikeType ?: return null
        if (type.isMarkedNullable || !type.isKPojoLikeType(calls.session)) return null
        return type.takeUnless { owner.referencesRow(scalar.rows) }
    }

    /**
     * An explicit label can select a Kotlin scalar captured outside the callback. Require a
     * directly resolved value independent of the row. An unsupported SQL expression must never
     * be evaluated against the model instance as though it were a Kotlin value.
     */
    fun capturedProjectionValue(expression: FirExpression): FirExpression? {
        if (expression !is FirLiteralExpression && expression !is FirPropertyAccessExpression) return null
        val type = expression.resolvedType.fullyExpandedType(calls.session) as? ConeClassLikeType ?: return null
        if (type.lookupTag.classId !in literalTypes || expression.referencesRow(scalar.rows)) return null
        return expression
    }

    /**
     * Resolve a property of a captured model, such as `this@source.name` or a JOIN source
     * passed into a generic query helper. Use the model's generated field metadata, so
     * evaluating the getter cannot change the selected column or discard source identity.
     */
    private fun modelColumn(expression: FirExpression): FirFunctionCall? {
        val access = expression as? FirPropertyAccessExpression ?: return null
        val owner = access.explicitReceiver ?: access.dispatchReceiver ?: return null
        if (capturedModelType(owner) == null) return null
        val property = access.callable() as? FirPropertySymbol ?: return null
        if (!property.fir.isStoredInEntityMetadata(calls.session)) return null
        return calls.emit(access, CompiledHelper.COLUMN, owner, calls.text(property.name.asString()))
    }

    /** An explicit cast on a query is a scalar result type hint. */
    fun query(expression: FirExpression): FirExpression? =
        expression.withoutCasts().takeIf { it.isSelectableQuery(calls.session, nullable = false) }

    /** Terminal methods and extensions both require a non-null selectable receiver. */
    private fun FirFunctionCall.scalarQueryReceiver(): FirExpression? =
        effectiveReceiver()?.takeIf { it.isSelectableQuery(calls.session, nullable = false) }

    /** Return the query receiver only for Kronos' no-argument scalar result terminal. */
    fun firstOrNullQuery(expression: FirExpression): FirExpression? {
        val call = expression.withoutCasts() as? FirFunctionCall ?: return null
        if (call.scalarQueryTerminal() != ScalarQueryTerminal.FIRST_OR_NULL) return null
        return call.scalarQueryReceiver()
    }

    /** Return a Kronos find query and its predicate for scalar projection lowering. */
    fun findQuery(expression: FirExpression): Pair<FirExpression, FirExpression>? {
        val call = expression.withoutCasts() as? FirFunctionCall ?: return null
        if (call.scalarQueryTerminal() != ScalarQueryTerminal.FIND) return null
        val query = call.scalarQueryReceiver() ?: return null
        val predicate = call.argumentList.arguments.singleOrNull() ?: return null
        return query to predicate
    }

    /**
     * Resolve a column, function expression, or explicit SQL string. A callable
     * reference can use the callback row or metadata from a separately named model.
     * An arbitrary Kotlin value remains outside projection lowering.
     */
    fun scalarItem(operand: FirExpression): Scalar? {
        if (operand is FirCallableReferenceAccess) {
            val property = operand.callable() as? FirPropertySymbol ?: return null
            val owner = referenceOwner(operand, property)
            if (owner != null) {
                return calls.emit(operand, CompiledHelper.COLUMN, owner, calls.text(property.name.asString()))
                    ?.let { Scalar(it, true) }
            }
            if (operand.explicitReceiver is FirResolvedQualifier) {
                return calls.qualifiedColumn(operand, property, scalar.rows)?.let { Scalar(it, true) }
            }
            return null
        }
        val result = scalar.readOperand(operand)
        if (result != null && (result.column || operand.stringLiteralValue() != null)) return result
        return modelColumn(operand)?.let { Scalar(it, true) }
    }

    private companion object {
        val tableScopes = setOf(KTableForSelectClassId, KTableForSortClassId)
        val aliasOwners = tableScopes + setOf(KronosFunctionExprClassId, KSelectableClassId)
        val readScopes = tableScopes + KTableForReferenceClassId
        val sortDirections = setOf(SortAscendingFunctionName, SortDescendingFunctionName)
        val literalTypes = setOf(
            StandardClassIds.Boolean, StandardClassIds.String, StandardClassIds.Char, StandardClassIds.Nothing,
            StandardClassIds.Byte, StandardClassIds.Short, StandardClassIds.Int, StandardClassIds.Long,
            StandardClassIds.Float, StandardClassIds.Double
        )
    }
}
