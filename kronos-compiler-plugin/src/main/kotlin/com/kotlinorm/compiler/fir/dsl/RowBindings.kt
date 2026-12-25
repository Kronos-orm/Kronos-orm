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

package com.kotlinorm.compiler.fir.dsl

import com.kotlinorm.compiler.fir.utils.accessForProperty
import com.kotlinorm.compiler.fir.utils.callable
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.visitors.FirDefaultVisitorVoid


/** Resolve row identity by symbol, including explicitly named and shadowed lambda parameters. */
internal class RowBindings(
    private val rows: List<FirValueParameterSymbol>,
    val isConflict: Boolean,
    private val optionalRows: Set<FirValueParameterSymbol> = emptySet(),
    private val outerRows: Set<FirValueParameterSymbol> = emptySet()
) {
    fun mayBeNull(expression: FirExpression): Boolean =
        nullExtended(expression) || (expression.coneTypeOrNull as? ConeClassLikeType)?.isMarkedNullable != false

    fun nullExtended(expression: FirExpression): Boolean {
        val field = expression as? FirPropertyAccessExpression ?: return false
        val receiver = field.explicitReceiver as? FirPropertyAccessExpression ?: return false
        return optionalRows.any { it == receiver.callable() }
    }

    fun contains(access: FirPropertyAccessExpression): Boolean {
        val symbol = access.callable() as? FirValueParameterSymbol ?: return false
        return symbol in rows || symbol in outerRows
    }

    /** A shared JOIN symbol belongs to this query first, even if it is also lexically enclosing. */
    fun isCorrelatedColumn(expression: FirExpression): Boolean {
        val column = expression as? FirPropertyAccessExpression ?: return false
        val owner = column.explicitReceiver as? FirPropertyAccessExpression ?: return false
        val symbol = owner.callable() as? FirValueParameterSymbol ?: return false
        return symbol in outerRows && symbol !in rows
    }

    /**
     * Resolve a class-qualified reference against an exact source type. A self-join
     * can have two sources of the same type, so leave ambiguous references unbound.
     */
    fun uniqueSourceAccess(
        origin: FirExpression,
        owner: ConeClassLikeType,
        property: FirPropertySymbol
    ): FirExpression? {
        val row = rows.asSequence().distinct().map { it.fir }.filter {
            (it.returnTypeRef as? FirResolvedTypeRef)?.coneType == owner
        }.singleOrNull() ?: return null
        return row.accessForProperty(origin, property)
    }

    fun ownsTarget(property: FirPropertyAccessExpression): Boolean {
        val receiver = property.explicitReceiver as? FirPropertyAccessExpression ?: return false
        return rows.isNotEmpty() && rows.first() == receiver.callable()
    }
}

/**
 * Detect dependencies on any row bound to the current callback. Compare resolved symbols
 * so a local variable with the same name as a row parameter remains an ordinary Kotlin value.
 * Stop walking as soon as one dependency is found.
 */
internal fun FirExpression.referencesRow(rows: RowBindings): Boolean {
    var found = false
    accept(object : FirDefaultVisitorVoid() {
        override fun visitElement(element: FirElement) {
            if (!found) element.acceptChildren(this)
        }

        override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
            if (rows.contains(propertyAccessExpression)) found = true
            else visitElement(propertyAccessExpression)
        }
    })
    return found
}

/** A row in the subject or test requires SQL CASE. Rows in branch results alone still allow Kotlin control flow. */
internal fun FirWhenExpression.hasRowCondition(rows: RowBindings): Boolean =
    subjectVariable?.initializer?.referencesRow(rows) == true || branches.any { it.condition.referencesRow(rows) }
