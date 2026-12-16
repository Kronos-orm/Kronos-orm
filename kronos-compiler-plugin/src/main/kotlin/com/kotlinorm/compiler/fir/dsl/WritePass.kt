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
import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildVariableAssignment
import org.jetbrains.kotlin.fir.symbols.SymbolInternals

/** Rewrite the entire callback or leave it intact. Never evaluate the RHS a second time. */
internal class WritePass(private val scalar: ScalarPass, private val scope: () -> FirExpression) {
    fun insert(expr: FirExpression): List<FirFunctionCall>? {
        return expr.projectionItems().map { item ->
            val value = item.projectionStatementOrNull() as? FirExpression ?: return null
            val source = scalar.read(value) ?: return null
            scalar.calls.emit(value, "compiledInsert", scope(), source.expression) ?: return null
        }
    }

    fun assignments(body: FirBlock): FirBlock? {
        val updates = body.statements.map { statement ->
            val assignment = statement as? FirVariableAssignment ?: return null
            val target = assignment.lValue as? FirPropertyAccessExpression ?: return null
            val field = scalar.read(target)?.takeIf { it.column } ?: return null
            val rhs = assignment.rValue
            // Subquery type hints must be stripped before the setter is invoked.
            if (rhs is FirTypeOperatorCall) return null
            val recorded = scalar.calls.emit(rhs, "compiledAssignment", scope(), field.expression, rhs) ?: return null
            buildVariableAssignment {
                source = assignment.source
                lValue = target
                rValue = recorded
            }
        }
        return buildBlock {
            source = body.source
            coneTypeOrNull = body.coneTypeOrNull
            statements.addAll(updates)
        }
    }
}
