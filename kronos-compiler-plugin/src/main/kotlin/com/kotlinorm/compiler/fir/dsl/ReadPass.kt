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

import com.kotlinorm.compiler.fir.isProjectionPair
import com.kotlinorm.compiler.fir.projectionItems
import com.kotlinorm.compiler.fir.projectionStatementOrNull
import com.kotlinorm.compiler.fir.stringLiteralValue
import com.kotlinorm.compiler.utils.CursorPageQueryClassId
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import com.kotlinorm.compiler.utils.OffsetPageQueryClassId
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.UnionClauseClassId
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.ClassId

/** Preserve source order. A partial projection must never replace a complete callback. */
internal class ReadPass(
    private val scalar: ScalarPass,
    private val scope: () -> FirExpression,
    private val row: FirValueParameter?
) {
    private val calls get() = scalar.calls

    fun collect(type: ClassId, expr: FirExpression): List<FirFunctionCall>? {
        return expr.projectionItems().map { item ->
            val value = item.projectionStatementOrNull() as? FirExpression ?: return null
            when (type) {
                KTableForReferenceClassId -> reference(value)
                KTableForSelectClassId -> projection(value)
                KTableForSortClassId -> ordering(value)
                else -> null
            } ?: return null
        }
    }

    private fun reference(value: FirExpression): FirFunctionCall? {
        val ref = value as? FirCallableReferenceAccess ?: return null
        val property = ref.callable() as? FirPropertySymbol ?: return null
        val source = when (val receiver = ref.explicitReceiver) {
            is FirPropertyAccessExpression -> receiver.takeIf { it.isRow() } ?: return null
            is FirResolvedQualifier -> {
                // Only the current model can supply metadata for a class-qualified reference.
                // A recursive cascade may also reference other models in the same collection.
                val parameter = row ?: return null
                val type = (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType ?: return null
                if (property.callableId?.classId != type.lookupTag.classId) return null
                buildPropertyAccessExpression {
                    source = ref.source
                    coneTypeOrNull = type
                    calleeReference = buildResolvedNamedReference {
                        source = ref.source
                        name = parameter.name
                        resolvedSymbol = parameter.symbol
                    }
                }
            }
            else -> return null
        }
        return calls.emit(ref, "compiledReference", scope(), source, calls.text(property.name.asString()))
    }

    private fun FirPropertyAccessExpression.isRow() = scalar.rows.contains(this)

    private fun FirExpression.modifier(vararg names: String): FirFunctionCall? {
        val call = this as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        if (id.classId != KTableForSelectClassId && id.classId != KTableForSortClassId) return null
        return call.takeIf { id.callableName.asString() in names }
    }

    private fun projection(value: FirExpression): FirFunctionCall? {
        val aliasCall = value.modifier("alias") ?: (value as? FirFunctionCall)?.takeIf { it.isProjectionPair() }
        val alias = if (aliasCall == null) "" else
            aliasCall.argumentList.arguments.singleOrNull()?.stringLiteralValue() ?: return null
        val operand = aliasCall?.explicitReceiver ?: value
        if (operand is FirPropertyAccessExpression && operand.isRow()) {
            return calls.emit(value, "compiledAll", scope(), operand)
        }
        val result = scalar.read(operand) ?: return null
        if (!result.column && operand.stringLiteralValue() == null) return null
        if (aliasCall == null && operand is FirFunctionCall && operand.calleeReference.name.asString() == "minus") return null
        return calls.emit(value, "compiledProject", scope(), result.expression, calls.text(alias))
    }

    private fun ordering(value: FirExpression): FirFunctionCall? {
        val direction = value.modifier("asc", "desc")
        val operand = direction?.explicitReceiver ?: value
        val item = when {
            operand is FirPropertyAccessExpression && operand.isRow() -> operand
            (operand.resolvedType as? ConeClassLikeType)?.lookupTag?.classId in selectableTypes -> operand
            else -> {
                val result = scalar.read(operand) ?: return null
                if (!result.column && operand.stringLiteralValue() == null) return null
                result.expression
            }
        }
        return calls.emit(value, "compiledSort", scope(), item,
            calls.text(direction?.calleeReference?.name?.asString() ?: "asc"))
    }

    private companion object {
        val selectableTypes = setOf(
            SelectClauseClassId, JoinedSelectQueryClassId, KSelectableClassId,
            UnionClauseClassId, OffsetPageQueryClassId, CursorPageQueryClassId
        )
    }
}
