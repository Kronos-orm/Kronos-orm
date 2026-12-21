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

import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.resolvers.Scalar
import com.kotlinorm.compiler.fir.utils.Comparison
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.comparison
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.expressions.FirCheckNotNullCall
import org.jetbrains.kotlin.fir.expressions.FirCheckedSafeCallSubject
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.resolvedType

/**
 * Resolve a relation path from declared metadata. Reading a Kotlin receiver could throw on an
 * unpopulated relation, including when a source-level safe call guards it. Accept only property
 * paths rooted in the query row and traverse intermediate KPojo declarations.
 */
internal fun FirScalarExpressionResolver.relatedColumn(expr: FirExpression): Scalar? {
    val chain = (if (expr is FirWhenExpression) expr.guardedField() else expr)?.propertyChain() ?: return null
    if (chain.size < 3 || !rows.contains(chain.first())) return null
    if (chain.subList(1, chain.lastIndex).any { !it.resolvedType.isKPojoLikeType(calls.session) }) return null
    val path = chain.drop(1).map {
        val property = it.callable() ?: return null
        if (property.fir.receiverParameter != null) return null
        calls.text(property.name.asString())
    }
    val names = calls.varargs(CompiledHelper.RELATED_COLUMN, path) ?: return null
    val value = calls.emit(expr, CompiledHelper.RELATED_COLUMN, chain.first(), names) ?: return null
    return Scalar(value, true)
}

/**
 * Return the resolved access path in root-to-leaf order. Smart casts, explicit casts and safe calls
 * can wrap an access without changing the fields referenced by its declared path. Start
 * from the last safe-call selector and use its checked subject to recover preceding steps.
 */
private fun FirExpression.propertyChain(): List<FirPropertyAccessExpression>? {
    return when (this) {
        is FirPropertyAccessExpression -> {
            val owner = explicitReceiver ?: return listOf(this)
            owner.propertyChain()?.plus(this)
        }
        is FirSafeCallExpression -> {
            val field = selector as? FirPropertyAccessExpression
            if (field != null) receiver.propertyChain()?.plus(field)
            else (selector as? FirSafeCallExpression)?.propertyChain()
        }
        is FirCheckedSafeCallSubject -> originalReceiverRef.value.propertyChain()
        is FirSmartCastExpression -> originalExpression.propertyChain()
        is FirCheckNotNullCall -> argumentList.arguments.singleOrNull()?.propertyChain()
        is FirTypeOperatorCall -> if (operation == FirOperation.AS || operation == FirOperation.SAFE_AS) {
            argumentList.arguments.singleOrNull()?.propertyChain()
        } else null
        else -> null
    }
}

private fun FirExpression.literalNull() = this is FirLiteralExpression && value == null

/**
 * Recognize an explicit null guard protecting a relation access. Compare resolved property symbols
 * along the entire path so a similar-looking guard on a different relation cannot be discarded.
 */
private fun FirWhenExpression.guardedField(): FirPropertyAccessExpression? {
    if (!hasSimpleAlternatives()) return null
    val comparison = branches.first().condition.comparison() ?: return null
    val guarded = comparison.nullCheckedPath() ?: return null
    val field = fieldWhenPresent(comparison.kind) ?: return null

    // A guard on user.manager cannot authorize a read of user.department.name.
    val relation = field.explicitReceiver?.propertyChain() ?: return null
    if (relation.size != guarded.size) return null
    return field.takeIf { relation.indices.all { relation[it].callable() == guarded[it].callable() } }
}

/** Require an unconditional else and exactly one expression on each control-flow path. */
private fun FirWhenExpression.hasSimpleAlternatives(): Boolean =
    subjectVariable == null && branches.size == 2 && branches.last().condition is FirElseIfTrueCondition &&
        branches.none { it.hasGuard || it.result.statements.size != 1 }

/** Support both path == null and null == path, without treating two arbitrary fields as a null guard. */
private fun Comparison.nullCheckedPath(): List<FirPropertyAccessExpression>? = when {
    left.literalNull() -> right.propertyChain()
    right.literalNull() -> left.propertyChain()
    else -> null
}

/** Only a null result on the absent branch allows the access to collapse to a relation field. */
private fun FirWhenExpression.fieldWhenPresent(kind: String): FirPropertyAccessExpression? {
    val nullIndex = when (kind) {
        "EQ" -> 0
        "NOT_EQ" -> 1
        else -> return null
    }
    val absent = branches[nullIndex].result.statements.single() as? FirExpression ?: return null
    if (!absent.literalNull()) return null
    return branches[1 - nullIndex].result.statements.single() as? FirPropertyAccessExpression
}
