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

import org.jetbrains.kotlin.fir.expressions.*
import org.jetbrains.kotlin.fir.expressions.builder.*
import org.jetbrains.kotlin.fir.symbols.SymbolInternals

internal class ConditionPass(val scalar: ScalarPass, val scope: () -> FirExpression) {
    fun predicate(expr: FirExpression): FirExpression? {
        val op = expr.comparison() ?: return null
        val calls = scalar.calls
        if (expr is FirBooleanOperatorExpression) {
            return calls.emit(expr, "compiledPredicate", scope(), calls.text(op.kind),
                predicate(op.left) ?: return null, predicate(op.right) ?: return null)
        }
        val left = scalar.read(op.left)?.takeIf { it.column } ?: return null
        val right = scalar.read(op.right)?.takeUnless { it.column } ?: return null
        val kind = if (op.right is FirLiteralExpression && op.right.value == null) {
            if (op.kind == "EQ") "NULL" else "NOT_NULL"
        } else op.kind
        return calls.emit(expr, "compiledPredicate", scope(), calls.text(kind), left.expression, right.expression)
    }
}
