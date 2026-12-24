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

package com.kotlinorm.compiler.fir.transformers

import com.kotlinorm.compiler.fir.dsl.compiledCallSiteId
import com.kotlinorm.compiler.fir.dsl.referencesRow
import com.kotlinorm.compiler.fir.generators.typeOfExpression
import com.kotlinorm.compiler.fir.resolvers.isBindableWriteScalar
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.types.resolvedType
import com.kotlinorm.compiler.fir.dsl.insert.InsertRows
import com.kotlinorm.compiler.fir.dsl.insert.insertRows
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.resolvers.FirWriteValueResolver
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.projectionStatementOrNull
import com.kotlinorm.compiler.fir.utils.resolvedCollectionArguments
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.KTableForInsertSelectClassId
import com.kotlinorm.compiler.utils.KronosFunctionExprClassId
import com.kotlinorm.compiler.utils.SelectAliasFunctionNameIdentifier
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.symbols.SymbolInternals

/**
 * Collects the source expressions for one INSERT SELECT projection.
 *
 * ```kotlin
 * SourceUser().select { [it.id, it.age] }.insertInto<ArchivedUser> {
 *     [it.id, it.age + 1]
 * }
 * ```
 *
 * The mapping records the source id column followed by an addition of the source age column and 1.
 * The planner matches columns by position. In [[it.id], [it.id + 1]], each inner
 * bracket records one independent row for every source record.
 */
internal class FirInsertSelectTransformer(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression,
    private val row: FirValueParameter?
) {
    private val values = FirWriteValueResolver(scalar)

    /**
     * Emit one INSERT recorder call for each expression in the mapping result.
     *
     * Resolve the operands before replacing the callback. An unsupported operand makes the whole
     * mapping unavailable for FIR rewriting, so a supported sibling cannot be inserted on its own.
     */
    fun collect(expr: FirExpression): List<FirFunctionCall>? {
        return when (val shape = expr.insertRows()) {
            InsertRows.Invalid -> null
            InsertRows.Flat -> collectFlat(expr)
            is InsertRows.Matrix -> shape.rows.map { row ->
                // Keep left-to-right evaluation within each row and across rows.
                val cells = row.map { cell -> resolveCell(cell) ?: return null }
                val arguments = scalar.calls.varargs(CompiledHelper.INSERT_ROW, cells) ?: return null
                scalar.calls.emit(expr, CompiledHelper.INSERT_ROW, scope(), arguments) ?: return null
            }
        }
    }

    /** Expand grouping factories in single-row callbacks while preserving captured lists as values. */
    private fun collectFlat(expr: FirExpression): List<FirFunctionCall>? {
        // Output labels belong to the source query. The insert mapping uses the value by position.
        val source = expr.insertAliasSourceOrNull()
        if (source != null) return collectFlat(source)

        // Only DSL collection syntax and known collection factories introduce mapping slots.
        // A captured list or a Kotlin lookup can still be a single value for a target column.
        val items = expr.resolvedCollectionArguments(insertScopes, includeKronosFactories = true)
        if (items != null) return collectItems(items)

        val value = resolveCell(expr) ?: return null
        return listOf(scalar.calls.emit(expr, CompiledHelper.INSERT, scope(), value) ?: return null)
    }

    /** Flatten nested groups in source order. Reject the entire mapping if any item fails. */
    private fun collectItems(items: List<FirExpression>): List<FirFunctionCall>? {
        val result = ArrayList<FirFunctionCall>(items.size)
        for (item in items) {
            val value = item.projectionStatementOrNull() as? FirExpression ?: return null
            result.addAll(collectFlat(value) ?: return null)
        }
        return result
    }

    /** Resolve a single SQL expression without evaluating a getter on the placeholder row. */
    private fun resolveCell(expr: FirExpression): FirExpression? {
        val cell = expr.projectionStatementOrNull() as? FirExpression ?: return null
        val operand = cell.insertAliasSourceOrNull() ?: cell
        val resolved = when (operand) {
            is FirCallableReferenceAccess -> values.referenceField(operand, row)
            else -> values.resolveInsertValue(operand, scope())
        } ?: return null
        return cacheCell(operand, resolved) ?: resolved
    }

    /**
     * A mapping can read a source column, a derived output label, or a captured scalar.
     * Preserve the resolved column reader so a generated label never becomes a physical
     * column by mistake. Only a wholly Kotlin operand may supply a runtime parameter.
     */
    private fun cacheCell(origin: FirExpression, resolved: FirExpression): FirExpression? {
        val calls = scalar.calls
        if (isInsertColumn(resolved)) {
            val site = origin.compiledCallSiteId("insert_column") ?: return null
            return calls.emit(origin, CompiledHelper.INSERT_COLUMN, calls.text(site), resolved)
        }
        if (origin !== resolved) return null
        return insertSlot(origin)
    }

    /** Include provider-resolved Other::property alongside row::property and derived labels. */
    private fun isInsertColumn(resolved: FirExpression): Boolean {
        val symbol = (resolved as? FirFunctionCall)?.callable() ?: return false
        val calls = scalar.calls
        return symbol == calls.resolve(CompiledHelper.COLUMN) ||
            symbol == calls.resolve(CompiledHelper.QUALIFIED_COLUMN) ||
            symbol == calls.resolve(CompiledHelper.INSERT_OUTPUT)
    }

    /** Bind a typed Kotlin value only when it has no dependency on the source row. */
    private fun insertSlot(origin: FirExpression): FirExpression? {
        val calls = scalar.calls
        if (origin is FirLiteralExpression || !origin.isBindableWriteScalar()) return null
        if (origin.referencesRow(scalar.rows)) return null
        val site = origin.compiledCallSiteId("insert_value") ?: return null
        val type = typeOfExpression(calls.session, origin.resolvedType) ?: return null
        return calls.emit(origin, CompiledHelper.INSERT_SLOT, calls.text(site), origin, type)
    }

    /** Strip alias calls on the compiler's query/expression types when collecting a positional value. */
    private fun FirExpression.insertAliasSourceOrNull(): FirExpression? {
        val call = this as? FirFunctionCall ?: return null
        val id = call.callable()?.callableId ?: return null
        if (id.callableName != SelectAliasFunctionNameIdentifier) return null
        if (id.classId != KronosFunctionExprClassId && id.classId != KSelectableClassId) return null
        return call.explicitReceiver
    }

    private companion object {
        val insertScopes = setOf(KTableForInsertSelectClassId)
    }
}
