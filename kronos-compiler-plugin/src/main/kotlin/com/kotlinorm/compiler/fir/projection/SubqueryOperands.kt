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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.utils.collectionLiteralItemsOrNull
import com.kotlinorm.compiler.fir.utils.isQuery
import com.kotlinorm.compiler.utils.CompareToFunctionName
import com.kotlinorm.compiler.utils.ContainsFunctionName
import com.kotlinorm.compiler.utils.EqualsFunctionName
import com.kotlinorm.compiler.utils.SelectAliasFunctionNameIdentifier
import com.kotlinorm.compiler.utils.SortAscendingFunctionName
import com.kotlinorm.compiler.utils.SortDescendingFunctionName
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall

private val ScalarReceiverOnlyFunctionNames = setOf(
    SelectAliasFunctionNameIdentifier,
    SortAscendingFunctionName,
    SortDescendingFunctionName
)
private val ScalarReceiverAndArgumentFunctionNames = setOf(CompareToFunctionName, EqualsFunctionName)

/**
 * Return selectable expressions only in positions that use a scalar query. Sort directions
 * and aliases consume a receiver. Comparisons can place the scalar query on either side.
 */
internal fun FirFunctionCall.scalarSubqueryCandidates(): List<FirExpression> {
    val name = calleeReference.name
    if (name in ScalarReceiverOnlyFunctionNames) {
        return receiverCandidates().filter { it.isQuery() }
    }
    if (name in ScalarReceiverAndArgumentFunctionNames) {
        return receiverCandidates().filter { it.isQuery() } +
            argumentList.arguments.filter { it.isQuery() }
    }
    return emptyList()
}

/**
 * Normalize the two predicate call shapes to a query and an expected width. For membership,
 * the query is the receiver and the argument is either one field or a row-value tuple.
 * Quantified comparisons take a query argument and require a one-column result.
 */
internal fun FirFunctionCall.predicateSubqueryCandidate(): PredicateSubqueryCandidate? {
    val name = calleeReference.name
    // Kotlin resolves row in query as query.contains(row), reversing the source operands.
    if (name == ContainsFunctionName) {
        val query = receiverCandidates().firstOrNull { it.isQuery() } ?: return null
        val left = argumentList.arguments.firstOrNull() ?: return null
        val tupleArity = left.rowValueTupleArity()
        return PredicateSubqueryCandidate(
            left = left,
            query = query,
            leftArity = tupleArity ?: 1,
            tupleArity = tupleArity,
        )
    }

    val query = argumentList.arguments.firstOrNull { it.isQuery() } ?: return null
    return PredicateSubqueryCandidate(
        left = this,
        query = query,
        leftArity = 1,
        tupleArity = null,
    )
}

internal fun FirFunctionCall.receiverCandidates(): List<FirExpression> {
    return listOfNotNull(explicitReceiver, dispatchReceiver, extensionReceiver).distinct()
}

private fun FirExpression.rowValueTupleArity(): Int? {
    return collectionLiteralItemsOrNull()?.size
}

internal data class PredicateSubqueryCandidate(
    val left: FirExpression,
    val query: FirExpression,
    val leftArity: Int,
    val tupleArity: Int?,
)
