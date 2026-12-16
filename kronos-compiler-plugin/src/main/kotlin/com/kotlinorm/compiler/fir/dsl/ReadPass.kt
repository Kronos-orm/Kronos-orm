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
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.name.ClassId

/** Preserve source order. A partial projection must never replace a complete callback. */
internal class ReadPass(private val scalar: ScalarPass, private val scope: () -> FirExpression) {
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
        val source = ref.explicitReceiver as? FirPropertyAccessExpression ?: return null
        if (!source.isRow()) return null
        val name = ref.callable()?.name?.asString() ?: return null
        return calls.emit(ref, "compiledReference", scope(), source, calls.text(name))
    }

    private fun FirPropertyAccessExpression.isRow() = scalar.lambda.valueParameters.any { it.symbol == callable() }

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
        if (operand is FirPropertyAccessExpression && operand.isRow()) {
            return calls.emit(value, "compiledAll", scope(), operand)
        }
        val result = scalar.read(operand) ?: return null
        if (!result.column && operand.stringLiteralValue() == null) return null
        return calls.emit(value, "compiledSort", scope(), result.expression,
            calls.text(direction?.calleeReference?.name?.asString() ?: "asc"))
    }
}
