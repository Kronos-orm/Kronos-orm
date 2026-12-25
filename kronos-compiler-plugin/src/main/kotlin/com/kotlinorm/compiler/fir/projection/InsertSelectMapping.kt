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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.dsl.insert.InsertRows
import com.kotlinorm.compiler.fir.dsl.insert.insertRows
import com.kotlinorm.compiler.fir.resolvers.isKronosColumn
import com.kotlinorm.compiler.fir.utils.collectionLiteralItemsOrNull
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.utils.InsertClauseClassId
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.PrimaryKeyAnnotationClassId
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.getBooleanArgument
import org.jetbrains.kotlin.fir.declarations.processAllDeclarations
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef

/**
 * Check mapping width once for a flat selector or a rectangular matrix. Any malformed
 * matrix is handled by InsertRowsChecker, so that it produces only one structural error.
 */
context(context: CheckerContext, reporter: DiagnosticReporter)
internal fun checkInsertSelectRows(call: FirFunctionCall, returned: FirStatement, target: List<ConeKotlinType>) {
    val rows = when (val shape = (returned as? FirExpression)?.insertRows()) {
        InsertRows.Invalid -> return
        is InsertRows.Matrix -> shape.rows
        else -> listOf(returned.collectionLiteralItemsOrNull() ?: return)
    }
    // Compare columns, not rows. A width error would invalidate every following type comparison.
    if (rows.first().size != target.size) {
        reporter.reportOn(returned.source ?: call.source, KronosProjectionDiagnostics.INSERT_SELECT_VALUE_COUNT_MISMATCH)
        return
    }
    for (row in rows) checkInsertSelectCells(row, target, returned)
}

/**
 * Check each simple value against its corresponding target. Keep the source of the individual
 * cell so a mismatch in the last row can be highlighted without reporting the whole matrix.
 */
context(context: CheckerContext, reporter: DiagnosticReporter)
private fun checkInsertSelectCells(row: List<FirStatement>, target: List<ConeKotlinType>, returned: FirStatement) {
    for ((index, value) in row.withIndex()) {
        // Nulls and expressions with unresolved types are handled by the Kotlin checker.
        val typed: FirExpression? = when (val cell = value.projectionStatementOrNull()) {
            is FirLiteralExpression -> cell.takeUnless { it.value == null }
            is FirPropertyAccessExpression -> cell
            else -> null
        }
        val type = typed?.coneTypeOrNull ?: continue
        if (!type.hasSameClassId(target[index])) {
            reporter.reportOn(value.source ?: returned.source, KronosProjectionDiagnostics.INSERT_SELECT_VALUE_TYPE_MISMATCH)
        }
    }
}

context(context: CheckerContext)
internal fun FirFunctionCall.insertTargetFieldTypes(): List<ConeKotlinType>? {
    val returnType = coneTypeOrNull as? ConeClassLikeType ?: return null
    if (returnType.lookupTag.classId != InsertClauseClassId) return null

    val targetArgument = returnType.typeArguments.firstOrNull() as? ConeKotlinTypeProjection ?: return null
    return targetArgument.type.targetInsertableFieldTypes()
}

/**
 * Collect the resolved types of target columns in declaration traversal order. Skip relations,
 * ignored columns and identity primary keys because those properties do not consume a value
 * from the INSERT SELECT selector.
 */
context(context: CheckerContext)
private fun ConeKotlinType.targetInsertableFieldTypes(): List<ConeKotlinType>? {
    val classSymbol = toClassSymbol(context.session) ?: return null
    val fieldTypes = mutableListOf<ConeKotlinType>()
    classSymbol.processAllDeclarations(context.session, FirResolvePhase.STATUS) { symbol ->
        val property = (symbol as? FirPropertySymbol)?.fir ?: return@processAllDeclarations
        if (property.isTargetInsertableColumn()) {
            val propertyType = (property.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return@processAllDeclarations
            fieldTypes += propertyType
        }
    }
    return fieldTypes
}

context(context: CheckerContext)
private fun FirProperty.isTargetInsertableColumn(): Boolean {
    if (!isKronosColumn(context.session)) return false
    return !isIdentityPrimaryKey()
}

context(context: CheckerContext)
private fun FirProperty.isIdentityPrimaryKey(): Boolean {
    val primaryKey = getAnnotationByClassId(PrimaryKeyAnnotationClassId, context.session) ?: return false
    return primaryKey.getBooleanArgument(MappingAnnotations.primaryKeyIdentity) == true
}

private fun ConeKotlinType.hasSameClassId(other: ConeKotlinType): Boolean {
    val left = this as? ConeClassLikeType ?: return true
    val right = other as? ConeClassLikeType ?: return true
    return left.lookupTag.classId == right.lookupTag.classId
}
