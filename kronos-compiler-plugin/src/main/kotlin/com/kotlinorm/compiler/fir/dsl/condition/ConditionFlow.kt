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

package com.kotlinorm.compiler.fir.dsl.condition

import org.jetbrains.kotlin.fir.expressions.ExhaustivenessStatus
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenBranch
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenExpression
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.types.ConstantValueKind

internal fun nullArgument() = buildLiteralExpression(null, ConstantValueKind.Null, null, setType = true)

internal fun booleanArgument(value: Boolean) =
    buildLiteralExpression(null, ConstantValueKind.Boolean, value, setType = true)

/**
 * Keep a condition gate in Kotlin so only the chosen arm can bind SQL parameters or
 * evaluate captured getters. For takeUnless, the false arm contributes the predicate.
 */
internal fun gatedCondition(
    origin: FirExpression,
    test: FirExpression,
    value: FirExpression,
    unless: Boolean,
    otherwise: FirExpression = nullArgument()
) =
    conditionBranches(origin, listOf(
        test to if (unless) otherwise else value,
        buildElseIfTrueCondition {} to if (unless) value else otherwise
    ), value)

/**
 * Rebuild the recorded expression around its original Kotlin branch conditions and subject.
 * Copy guard metadata and source positions before adding a single typed expression to each arm.
 */
internal fun conditionBranches(
    origin: FirExpression,
    arms: List<Pair<FirExpression, FirExpression>>,
    resultTypeSource: FirExpression
): FirWhenExpression = buildWhenExpression {
    source = origin.source
    coneTypeOrNull = resultTypeSource.resolvedType
    subjectVariable = (origin as? FirWhenExpression)?.subjectVariable
    usedAsExpression = true
    exhaustivenessStatus = ExhaustivenessStatus.ProperlyExhaustive
    arms.forEachIndexed { index, (test, value) ->
        val original = (origin as? FirWhenExpression)?.branches?.getOrNull(index)
        branches += buildWhenBranch(original?.hasGuard == true) {
            // FIR2IR starts at the branch source and ends at the result. In a
            // takeIf call the test is written *after* the predicate it guards.
            source = original?.source ?: origin.source
            condition = test
            result = buildBlock {
                source = value.source
                coneTypeOrNull = value.resolvedType
                statements += value
            }
        }
    }
}
