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

package com.kotlinorm.compiler.fir.dsl.insert

import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.fir.utils.resolvedCollectionArguments
import com.kotlinorm.compiler.utils.KTableForInsertSelectClassId
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirFunctionCallOrigin
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression

/** A flat mapping is one projection. Only explicit nested brackets create multiple rows. */
internal sealed interface InsertRows {
    data object Flat : InsertRows
    data object Invalid : InsertRows
    data class Matrix(val rows: List<List<FirExpression>>) : InsertRows
}

/**
 * Split [[it.id, 1], [it.id + 1, 2]] before the ordinary projection flattener
 * loses the row boundaries. Collection factories in a flat mapping retain their
 * existing grouping semantics. A captured collection is still a single value.
 */
internal fun FirExpression.insertRows(): InsertRows {
    val items = bracketItems() ?: return InsertRows.Flat
    if (items.isEmpty()) return InsertRows.Invalid
    val nested = items.map { it.bracketItems() }
    if (nested.all { it == null }) return InsertRows.Flat

    // Never reinterpret a malformed matrix as a wider single row.
    val rows = nested.map { it ?: return InsertRows.Invalid }
    val width = rows.first().size
    if (width == 0 || rows.any { it.size != width }) return InsertRows.Invalid
    if (rows.any { row -> row.any { it.bracketItems() != null } }) return InsertRows.Invalid
    return InsertRows.Matrix(rows)
}

/**
 * Before resolution brackets are a collection literal. After resolution they can be
 * an operator call or a compiler-generated standard collection factory. The factory
 * also accepts ordinary listOf calls, so check the call origin before unpacking.
 * Only known collection symbols and the insert scope's get operator qualify.
 */
private fun FirExpression.bracketItems(): List<FirExpression>? {
    val value = projectionStatementOrNull() as? FirExpression ?: return null
    if (value !is FirCollectionLiteral &&
        (value !is FirFunctionCall || value.origin == FirFunctionCallOrigin.Regular)
    ) return null
    val arguments = value.resolvedCollectionArguments(setOf(KTableForInsertSelectClassId)) ?: return null
    return (arguments.singleOrNull() as? FirVarargArgumentsExpression)?.arguments ?: arguments
}
