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

import com.kotlinorm.compiler.fir.dsl.condition.KronosConditionDiagnostics
import com.kotlinorm.compiler.fir.utils.selectedTypeArgumentOrNull
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Compare each modeled UNION operand to the first projection, including operands packed in
 * a vararg. Check arity before comparing corresponding field types. Leave unmodeled selections
 * alone because they do not expose a statically known projection schema.
 */
context(context: CheckerContext, reporter: DiagnosticReporter)
@OptIn(UnresolvedExpressionTypeAccess::class)
internal fun checkUnionProjection(call: FirFunctionCall) {
    // In com.kotlinorm.orm.union.union(a, b) the explicit receiver is a package.
    // Only an infix extension contributes a query before the value arguments.
    val operands = listOfNotNull(call.extensionReceiver) + call.argumentList.arguments.flatMap {
        if (it is FirVarargArgumentsExpression) it.arguments else listOf(it)
    }
    // Obtain the generated result type from each query, never its source entity.
    fun fields(expression: FirExpression): List<KronosProjectionField>? {
        val type = expression.coneTypeOrNull as? ConeClassLikeType ?: return null
        val selected = type.selectedTypeArgumentOrNull() as? ConeClassLikeType ?: return null
        return KronosProjectionRegistry.find(context.session, selected.lookupTag.classId)?.fields
    }
    // Match columns by position in the select list.
    val expected = operands.firstOrNull()?.let(::fields) ?: return
    for (operand in operands.drop(1)) {
        val actual = fields(operand) ?: continue
        if (actual.size != expected.size) {
            reporter.reportOn(operand.source, KronosConditionDiagnostics.UNION_ARITY)
        } else if (expected.indices.any { incompatibleColumns(expected[it].type, actual[it].type) }) {
            reporter.reportOn(operand.source, KronosConditionDiagnostics.UNION_TYPE)
        }
    }
}

/** Reject only proven mismatches. Unknown types may have a codec selected at runtime. */
private fun incompatibleColumns(left: ConeKotlinType, right: ConeKotlinType): Boolean {
    val expected = left.unionFamily() ?: return false
    val actual = right.unionFamily() ?: return false
    return expected != actual
}

private enum class UnionFamily { NUMBER, TEXT, BOOLEAN }

private fun ConeKotlinType.unionFamily(): UnionFamily? = when ((this as? ConeClassLikeType)?.lookupTag?.classId) {
    StandardClassIds.Byte, StandardClassIds.Short, StandardClassIds.Int, StandardClassIds.Long,
    StandardClassIds.Float, StandardClassIds.Double, ProjectionSymbols.bigDecimal,
    ProjectionSymbols.bigInteger -> UnionFamily.NUMBER
    StandardClassIds.String, StandardClassIds.Char -> UnionFamily.TEXT
    StandardClassIds.Boolean -> UnionFamily.BOOLEAN
    else -> null
}
