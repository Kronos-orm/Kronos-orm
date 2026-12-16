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

import com.kotlinorm.compiler.fir.projectionItems
import com.kotlinorm.compiler.fir.projectionStatementOrNull
import com.kotlinorm.compiler.utils.KTableForSetClassId
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildVariableAssignment
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.isSubtypeOf

/** Rewrite the entire callback or leave it intact. Never evaluate the RHS a second time. */
internal class WritePass(private val scalar: ScalarPass, private val scope: () -> FirExpression) {
    fun insert(expr: FirExpression): List<FirFunctionCall>? {
        return expr.projectionItems().map { item ->
            val value = item.projectionStatementOrNull() as? FirExpression ?: return null
            val source = scalar.read(value) ?: return null
            scalar.calls.emit(value, "compiledInsert", scope(), source.expression) ?: return null
        }
    }

    private fun targetField(target: FirPropertyAccessExpression): FirFunctionCall? {
        if (!scalar.rows.ownsTarget(target)) return null
        val name = target.callable()?.name?.asString() ?: return null
        return scalar.calls.emit(target, "compiledColumn", target.explicitReceiver ?: return null, scalar.calls.text(name))
    }

    private fun incrementOperator(call: FirFunctionCall): String? {
        val id = call.callable()?.callableId ?: return null
        if (id.classId != KTableForSetClassId) return null
        return when (id.callableName.asString()) {
            "plusAssign" -> "add"
            "minusAssign" -> "sub"
            else -> null
        }
    }

    private fun increment(call: FirFunctionCall): FirFunctionCall? {
        val op = incrementOperator(call) ?: return null
        val target = call.explicitReceiver as? FirPropertyAccessExpression ?: return null
        val field = targetField(target) ?: return null
        val current = scalar.read(target)?.expression ?: return null
        val amount = scalar.read(call.argumentList.arguments.singleOrNull() ?: return null) ?: return null
        val value = scalar.calls.function(call, op, listOf(current, amount.expression)) ?: return null
        return scalar.calls.emit(call, "compiledSet", scope(), field, value)
    }

    private fun sqlAssignment(
        target: FirPropertyAccessExpression,
        field: FirFunctionCall,
        rhs: FirExpression
    ): FirFunctionCall? {
        // Eliding the setter must not turn invalid Kotlin assignments into valid SQL.
        if (!rhs.resolvedType.isSubtypeOf(target.resolvedType, scalar.calls.session)) return null
        val value = scalar.read(rhs)?.expression ?: return null
        return scalar.calls.emit(rhs, "compiledSet", scope(), field, value)
    }

    private fun assignment(statement: FirVariableAssignment, sqlOnly: Boolean): FirStatement? {
        val target = statement.lValue as? FirPropertyAccessExpression ?: return null
        val field = targetField(target) ?: return null
        val rhs = statement.rValue
        // Subquery type hints must be stripped before the setter is invoked.
        if (rhs is FirTypeOperatorCall) return null
        if (sqlOnly) return sqlAssignment(target, field, rhs)
        val recorded = scalar.calls.emit(rhs, "compiledAssignment", scope(), field, rhs) ?: return null
        return buildVariableAssignment {
            source = statement.source
            lValue = target
            rValue = recorded
        }
    }

    fun assignments(body: FirBlock, sqlOnly: Boolean): FirBlock? {
        if (sqlOnly && body.statements.isEmpty()) return null
        val updates = body.statements.map { statement ->
            when {
                sqlOnly && statement is FirFunctionCall -> increment(statement)
                statement is FirVariableAssignment -> assignment(statement, sqlOnly)
                else -> null
            } ?: return null
        }
        return buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            statements.addAll(updates)
        }
    }
}
