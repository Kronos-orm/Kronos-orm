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
import com.kotlinorm.compiler.fir.projection.ProjectionSymbols
import com.kotlinorm.compiler.fir.utils.accessForProperty
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.callbackCandidates
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.queryOperandOfCast
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.receiverType
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Resolves operands in write callbacks. For example, a captured nextAge is a runtime argument,
 * while it.age + 1 must be lowered as a SQL expression.
 */
internal class FirWriteValueResolver(private val scalar: FirScalarExpressionResolver) {
    /**
     * Resolve an insert value, including casts that declare a scalar subquery's result type.
     * The INSERT recorder can also bind the result of a known ordinary function that explicitly
     * receives the scope and row. Its Kotlin invocation remains a single operand.
     */
    fun resolveInsertValue(value: FirExpression, scope: FirExpression): FirExpression? =
        value.queryOperandOfCast(scalar.calls.session)
            ?: scalarValue(value)
            ?: (value as? FirFunctionCall)?.takeIf { it.isOrdinaryRowInvoke(scope) }

    /**
     * Recognize an ordinary Function2 invoked with the exact INSERT scope and row. A DSL extension
     * callback has the same resolved invoke symbol, so the receiver type and the source lambdas must agree
     * that this is a plain function. In particular, do not record a forwarded DSL callback's result
     * after that callback has populated the scope itself.
     */
    private fun FirFunctionCall.isOrdinaryRowInvoke(scope: FirExpression): Boolean {
        if (callable()?.callableId != ProjectionSymbols.invokeRowCallback) return false
        // Passing the whole row explicitly is intentional. Passing a property may read a dummy row.
        val argumentScope = argumentList.arguments.getOrNull(0) as? FirThisReceiverExpression ?: return false
        val scopeSymbol = (scope as? FirThisReceiverExpression)?.calleeReference?.boundSymbol ?: return false
        if (argumentScope.calleeReference.boundSymbol != scopeSymbol) return false
        val row = argumentList.arguments.getOrNull(1) as? FirPropertyAccessExpression ?: return false
        if (!scalar.rows.contains(row)) return false
        // The resolved invoke symbol alone does not distinguish extension and ordinary function values.
        val function = explicitReceiver ?: dispatchReceiver ?: return false
        if (function.resolvedType.receiverType(scalar.calls.session) != null) return false
        val candidates = function.callbackCandidates()
        return candidates.isNotEmpty() && candidates.all { it.lambda.receiverParameter == null }
    }

    /** Preserve captured Kotlin values. Column-dependent expressions require complete SQL lowering. */
    fun scalarValue(value: FirExpression): FirExpression? {
        scalar.read(value)?.let { return it.expression }
        return value.takeUnless { it.referencesRow(scalar.rows) }
    }

    /**
     * Read a column from a Kotlin property reference without invoking its getter.
     *
     * A bound reference such as `row::id` retains that owner. An unbound reference such as `User::id`
     * binds to the mapping row when both refer to the same entity. References to other entities use
     * a qualified field so a same-named column on the mapping row cannot take its place.
     */
    fun referenceField(ref: FirCallableReferenceAccess, row: FirValueParameter?): FirFunctionCall? {
        val property = ref.callable() as? FirPropertySymbol ?: return null
        val receiver = ref.explicitReceiver ?: return null
        if (receiver !is FirResolvedQualifier) return boundColumn(ref, property, receiver)
        return unboundColumn(ref, property, row ?: return null)
    }

    /** Bind User::id to the mapped row only when that row represents User. */
    private fun unboundColumn(
        ref: FirCallableReferenceAccess,
        property: FirPropertySymbol,
        parameter: FirValueParameter,
    ): FirFunctionCall? {
        // A different model must retain its source's table identity.
        val type = (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return null
        if (type.lookupTag.classId != property.callableId?.classId) {
            return scalar.calls.qualifiedColumn(ref, property, rows = scalar.rows)
        }
        val owner = parameter.accessForProperty(ref, property) ?: return null
        return boundColumn(ref, property, owner)
    }

    /** Use the actual owner to distinguish a current row from an incoming insert row. */
    private fun boundColumn(
        ref: FirCallableReferenceAccess,
        property: FirPropertySymbol,
        owner: FirExpression,
    ): FirFunctionCall? {
        if (!owner.resolvedType.isKPojoLikeType(scalar.calls.session)) return null
        return scalar.calls.emit(ref, scalar.columnReader(owner), owner, scalar.calls.text(property.name.asString()))
    }
}

/** These concrete types carry all scalar codec information in their declared Kotlin type. */
private val writeScalarTypes = setOf(
    StandardClassIds.Boolean, StandardClassIds.Byte, StandardClassIds.Short,
    StandardClassIds.Int, StandardClassIds.Long, StandardClassIds.Float,
    StandardClassIds.Double, StandardClassIds.Char, StandardClassIds.String
)

/** Preserve generic and custom values on the metadata-aware path. */
internal fun FirExpression.isBindableWriteScalar(): Boolean =
    (resolvedType as? ConeClassLikeType)?.lookupTag?.classId?.let { it in writeScalarTypes } == true
