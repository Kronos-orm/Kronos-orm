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

package com.kotlinorm.compiler.fir.utils

import com.kotlinorm.compiler.fir.dsl.RowBindings
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.SubqueryQuantifierFunctionNames
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirComparisonExpression
import org.jetbrains.kotlin.fir.expressions.FirEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.references.FirResolvedErrorReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Prefer the receiver written in the source. When FIR binds it implicitly, the
 * extension value is the operand and the dispatch receiver may just be the DSL scope.
 */
internal fun FirQualifiedAccessExpression.effectiveReceiver(): FirExpression? =
    explicitReceiver ?: extensionReceiver ?: dispatchReceiver

internal fun FirQualifiedAccessExpression.callable() =
    (calleeReference as? FirResolvedNamedReference)?.takeUnless { it is FirResolvedErrorReference }
        ?.resolvedSymbol as? FirCallableSymbol<*>

internal data class Comparison(val kind: String, val left: FirExpression, val right: FirExpression) {
    /** A positive WHERE equality against a non-null value rejects both UNKNOWN and false.
     * In a projected Boolean, or for !=, the difference is observable. */
    fun sqlKind(rows: RowBindings, predicate: Boolean): String {
        if (kind != "EQ" && kind != "NOT_EQ") return kind
        val lhs = rows.mayBeNull(left)
        val rhs = rows.mayBeNull(right)
        if (!requiresNullSafeEquality(lhs, rhs, predicate)) return kind
        return if (kind == "EQ") "NULL_SAFE_EQ" else "NULL_SAFE_NE"
    }

    private fun requiresNullSafeEquality(lhs: Boolean, rhs: Boolean, predicate: Boolean): Boolean =
        if (predicate && kind == "EQ") lhs && rhs else lhs || rhs
}

internal fun CallableId.isBooleanNot(): Boolean =
    this == KotlinStdlib.booleanNot

private fun FirFunctionCall.negatedEquality(): Comparison? {
    if (callable()?.callableId?.isBooleanNot() != true) return null
    val comparison = (explicitReceiver as? FirEqualityOperatorCall)?.comparison() ?: return null
    return comparison.copy(kind = if (comparison.kind == "EQ") "NOT_EQ" else "EQ")
}

/**
 * Extract operands from the resolved FIR forms of relational operators, equality, and
 * short-circuit conjunctions. A Boolean negation of equality flips the comparison kind
 * while preserving the original operands; other function calls do not describe comparisons.
 */
internal fun FirExpression.comparison(): Comparison? = when (this) {
    is FirFunctionCall -> negatedEquality()
    is FirComparisonExpression -> {
        val receiver = compareToCall.explicitReceiver
        val argument = compareToCall.argumentList.arguments.singleOrNull()
        if (receiver == null || argument == null) null else Comparison(operation.name, receiver, argument)
    }
    is FirEqualityOperatorCall -> if (operation == FirOperation.EQ || operation == FirOperation.NOT_EQ) {
        Comparison(operation.name, argumentList.arguments.first(), argumentList.arguments.last())
    } else null
    is FirBooleanOperatorExpression -> Comparison(kind.name, leftOperand, rightOperand)
    else -> null
}

internal fun FirExpression.isQuery() = (coneTypeOrNull as? ConeClassLikeType)?.lookupTag?.classId?.isSelectableType() == true

internal fun FirExpression.isQuantifiedQuery(): Boolean {
    val id = (this as? FirFunctionCall)?.callable()?.callableId ?: return false
    return id.classId == KTableForConditionClassId && id.callableName in SubqueryQuantifierFunctionNames
}

internal fun FirExpression.isMembershipSource(): Boolean {
    if (isQuery()) return true
    val type = (coneTypeOrNull as? ConeClassLikeType)?.lookupTag?.classId ?: return false
    return type.packageFqName == KotlinStdlib.collections || type in KotlinStdlib.arrayTypes
}

/** Expose the source of an explicit cast; other type operations carry their own semantics. */
internal fun FirExpression.castOperandOrNull(): FirExpression? = (this as? FirTypeOperatorCall)
    ?.takeIf { it.operation == FirOperation.AS || it.operation == FirOperation.SAFE_AS }
    ?.argumentList?.arguments?.singleOrNull()

/** Strip casts where the surrounding DSL already determines the SQL operand's role. */
internal tailrec fun FirExpression.withoutCasts(): FirExpression {
    val operand = castOperandOrNull() ?: return this
    return operand.withoutCasts()
}

/** Inspect a named or spread argument without changing the call's resolved parameter mapping. */
internal tailrec fun FirExpression.argumentValue(): FirExpression =
    if (this is FirWrappedArgumentExpression) expression.argumentValue() else this

/**
 * Match the resolved contains and rangeTo declarations together. Only a closed Kotlin
 * range has inclusive bounds that can be passed unchanged to SQL BETWEEN. This excludes
 * until, stepped progressions, custom contains extensions and application range types.
 */
internal fun FirFunctionCall.closedRangeReceiver(): FirFunctionCall? {
    val contains = callable()?.callableId ?: return null
    if (contains.callableName != OperatorNameConventions.CONTAINS) return null
    if (contains.classId != KTableForConditionClassId && contains.packageName != KotlinStdlib.ranges) return null
    // The receiver of contains is the entire range expression in both filter and when.
    val range = explicitReceiver as? FirFunctionCall ?: return null
    val factory = range.callable()?.callableId ?: return null
    return range.takeIf {
        factory.callableName == OperatorNameConventions.RANGE_TO && factory.packageName in KotlinStdlib.rangePackages
    }
}
