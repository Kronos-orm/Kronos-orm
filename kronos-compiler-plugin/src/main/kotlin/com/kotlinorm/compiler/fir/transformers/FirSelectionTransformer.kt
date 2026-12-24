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

package com.kotlinorm.compiler.fir.transformers

import com.kotlinorm.compiler.fir.dsl.qualifiedColumn
import com.kotlinorm.compiler.fir.dsl.compiledCallSiteId
import com.kotlinorm.compiler.fir.resolvers.FirReadOperandResolver
import com.kotlinorm.compiler.fir.resolvers.FirScalarExpressionResolver
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.projectionAliasValue
import com.kotlinorm.compiler.fir.utils.stringLiteralValue
import com.kotlinorm.compiler.fir.utils.withoutCasts
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.constructorArgumentLabel
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.name.ClassId

/**
 * Records read items in the order declared by the callback.
 *
 * ```kotlin
 * User().select { [it.id, it.username.alias("name")] }
 * ```
 *
 * This records the id column first, then the username column with the output name
 * "name". The transformer also handles ordering and cascade references, using
 * [FirReadOperandResolver] to interpret common syntax.
 */
internal class FirSelectionTransformer(
    private val scalar: FirScalarExpressionResolver,
    private val scope: () -> FirExpression,
    private val row: FirValueParameter?
) {
    private val calls get() = scalar.calls
    private val operands = FirReadOperandResolver(scalar, row)

    /**
     * Resolve the callback scope once and build recorder calls in selector order.
     * If any item is unsupported, the caller receives no calls and the original
     * callback keeps its complete field list and evaluation order.
     */
    fun collect(type: ClassId, expr: FirExpression): List<FirFunctionCall>? {
        val collectItem: (FirExpression) -> FirFunctionCall? = when (type) {
            KTableForReferenceClassId -> ::reference
            KTableForSelectClassId -> ::projection
            KTableForSortClassId -> ::ordering
            else -> return null
        }
        return operands.items(expr).map { collectItem(it) ?: return null }
    }

    /**
     * A constructor consumes exactly one result position per supplied argument. Distinct labels
     * preserve repeated fields. A Kotlin string here is a bound value, never a raw SQL fragment.
     */
    fun constructorArguments(arguments: List<FirExpression>): List<FirFunctionCall>? =
        arguments.mapIndexed { index, value ->
            val alias = constructorArgumentLabel(index + 1)
            if (value is FirLiteralExpression) {
                calls.emit(value, CompiledHelper.PROJECT_VALUE, scope(), value, calls.text(alias)) ?: return null
            } else {
                projectItem(value, value, alias) ?: return null
            }
        }

    /** Collect one cascade property. A foreign unbound reference keeps its model's metadata. */
    private fun reference(value: FirExpression): FirFunctionCall? {
        val ref = value as? FirCallableReferenceAccess ?: return null
        val property = ref.callable() as? FirPropertySymbol ?: return null
        val owner = operands.referenceOwner(ref, property)
        if (owner != null) {
            return calls.emit(ref, CompiledHelper.REFERENCE, scope(), owner, calls.text(property.name.asString()))
        }
        if (ref.explicitReceiver !is FirResolvedQualifier) return null
        val field = calls.qualifiedColumn(ref, property, scalar.rows) ?: return null
        return calls.emit(ref, CompiledHelper.COLLECT_REFERENCE, scope(), field)
    }

    /**
     * Handle row expansion and scalar subqueries before plain scalar projections.
     * The output label comes from a literal alias or pair. A source-row subtraction
     * expands the remaining fields and enters the exclusion path as one unit.
     */
    private fun projection(value: FirExpression): FirFunctionCall? {
        val aliasCall = operands.alias(value)
        val alias = if (aliasCall == null) null else {
            aliasCall.argumentList.arguments.singleOrNull()?.projectionAliasValue() ?: return null
        }
        val operand = aliasCall?.let(operands::operand) ?: value
        if (operands.isWholeSource(operand)) {
            return calls.emit(value, CompiledHelper.ALL, scope(), operand)
        }
        val exclusion = operands.columnExclusion(operand)
        if (exclusion != null) {
            // Excluding columns produces several output items, so it cannot have one alias.
            return if (alias == null) expandExclusion(exclusion) else null
        }
        return projectItem(value, operand, alias)
    }

    /**
     * Scalar terminals inside a projection contribute a subquery to the enclosing SQL.
     * A bare query is only a projection item when explicitly labelled. Other operands
     * retain ordinary scalar resolution and cannot implicitly execute a Kotlin query.
     */
    private fun projectItem(value: FirExpression, operand: FirExpression, alias: String?): FirFunctionCall? {
        val findQuery = operands.findQuery(operand)
        if (findQuery != null) {
            return calls.emit(
                value, CompiledHelper.FIND_SUBQUERY, scope(), findQuery.first, findQuery.second, calls.text(alias.orEmpty())
            )
        }
        // Preserve the terminal's row limit even when the user also names the result.
        val first = operands.firstOrNullQuery(operand)
        if (first != null) {
            return calls.emit(value, CompiledHelper.FIRST_OR_NULL_SUBQUERY, scope(), first, calls.text(alias.orEmpty()))
        }
        val query = if (alias != null) operands.query(operand) else null
        if (query != null) return calls.emit(value, CompiledHelper.SUBQUERY, scope(), query, calls.text(alias.orEmpty()))
        return projectScalar(value, operand, alias)
    }

    /** Keep captured Kotlin literals separate from the DSL's raw SQL strings. */
    private fun projectScalar(value: FirExpression, operand: FirExpression, alias: String?): FirFunctionCall? {
        val expression = operand.withoutCasts()
        val resolved = operands.scalarItem(expression)
        if (resolved != null) {
            val item = resolved.expression
            compiledDirectColumnCall(value, item, alias, ordering = null)?.let { return it }
            compiledDirectFunctionCall(value, item, alias, ordering = null)?.let { return it }
            // Carry only a final output label into Core. Nested expression nodes have no aliases.
            val name = resolved.sqlName
            if (name != null) {
                val output = alias?.takeIf { it.isNotEmpty() } ?: name.lowercase()
                return calls.emit(value, CompiledHelper.PROJECT_EXPRESSION, scope(), item, calls.text(output))
            }
            return calls.emit(value, CompiledHelper.PROJECT, scope(), item, calls.text(alias.orEmpty()))
        }
        if (alias == null) return null
        val captured = operands.capturedProjectionValue(expression) ?: return null
        return calls.emit(value, CompiledHelper.PROJECT_VALUE, scope(), captured, calls.text(alias))
    }

    /**
     * Direct row fields have a fixed SQL-node shape and can reuse the Core column node.
     * Keep aliases and source Field metadata on the execution-local DSL scope, and fall back
     * for functions, relation helpers, subqueries, and any source lacking a stable call-site id.
     */
    private fun compiledDirectColumnCall(
        origin: FirExpression,
        item: FirExpression,
        alias: String?,
        ordering: String?
    ): FirFunctionCall? {
        val column = item as? FirFunctionCall ?: return null
        val callable = column.callable()?.callableId ?: return null
        if (callable.asSingleFqName() != CompiledHelper.COLUMN.fqName) return null
        val owner = column.argumentList.arguments.getOrNull(0) ?: return null
        val fieldName = column.argumentList.arguments.getOrNull(1) as? FirLiteralExpression ?: return null
        val field = fieldName.value as? String ?: return null
        val callSiteId = origin.compiledCallSiteId() ?: return null
        val shapeCode = if (ordering == null) 0x0001_0002L else 0x0001_0003L
        return if (ordering == null) {
            calls.emit(
                origin,
                CompiledHelper.PROJECT_COLUMN,
                scope(),
                owner,
                calls.text(field),
                calls.text(alias.orEmpty()),
                calls.text(callSiteId),
                calls.long(shapeCode)
            )
        } else {
            calls.emit(
                origin,
                CompiledHelper.SORT_COLUMN,
                scope(),
                owner,
                calls.text(field),
                calls.text(ordering),
                calls.text(callSiteId),
                calls.long(shapeCode)
            )
        }
    }

    /**
     * Walk a chained exclusion such as row - row.id - [row.name, row.age].
     * Record names independently of how each property is referenced, then resolve
     * the original row once and expand it in metadata order at runtime.
     */
    private fun expandExclusion(first: FirFunctionCall): FirFunctionCall? {
        var minus = first
        val excluded = linkedSetOf<String>()
        var owner: FirExpression
        while (true) {
            // Read the outer subtraction first. The set deduplicates repeated exclusions.
            excluded.addAll(operands.excludedColumns(minus) ?: return null)
            owner = operands.operand(minus) ?: return null
            minus = operands.columnExclusion(owner) ?: break
        }
        // Only a callback source can expand into the query's selected columns.
        if (!operands.isRow(owner)) return null
        val names = calls.varargs(CompiledHelper.EXCEPT, excluded.map(calls::text)) ?: return null
        return calls.emit(first, CompiledHelper.EXCEPT, scope(), owner, names)
    }

    /** Record whole rows, scalar subqueries and column expressions through the same sort helper. */
    private fun ordering(value: FirExpression): FirFunctionCall? {
        val direction = operands.sortDirection(value)
        val operand = (direction?.let(operands::operand) ?: value).withoutCasts()
        val item = if (operands.isRow(operand)) operand else operands.query(operand) ?: operands.scalarItem(operand)?.expression
        if (item == null) return null
        // A stored selector can be reused by both directions. Let its active scope decide the default.
        val operator = direction?.callable()?.name?.asString().orEmpty()
        compiledDirectColumnCall(value, item, alias = null, ordering = operator)?.let { return it }
        compiledDirectFunctionCall(value, item, alias = null, ordering = operator)?.let { return it }
        return calls.emit(value, CompiledHelper.SORT, scope(), item, calls.text(operator))
    }

    /**
     * A zero-argument projection can share its label with the function. A unary function
     * can bind one source column directly. Arithmetic, multiple arguments and nested SQL
     * expressions keep the general lowering because their full child shape is not keyed here.
     */
    private fun compiledDirectFunctionCall(
        origin: FirExpression,
        item: FirExpression,
        alias: String?,
        ordering: String?
    ): FirFunctionCall? {
        val function = item as? FirFunctionCall ?: return null
        val functionId = function.callable()?.callableId ?: return null
        // Both helpers use the SQL name resolved by FirSqlFunctionResolver, including
        // annotation overrides. The cached form has an extra leading call-site argument.
        val nameIndex = when (functionId.asSingleFqName()) {
            CompiledHelper.FUNCTION.fqName -> 0
            CompiledHelper.CACHED_FUNCTION.fqName -> 1
            else -> return null
        }
        val arguments = function.argumentList.arguments
        val functionName = arguments.getOrNull(nameIndex)?.stringLiteralValue() ?: return null
        val values = arguments.getOrNull(nameIndex + 1) as? FirVarargArgumentsExpression ?: return null
        if (values.arguments.isEmpty() && ordering == null) {
            val site = origin.compiledCallSiteId() ?: return null
            return calls.emit(
                origin, CompiledHelper.PROJECT_NULLARY_FUNCTION, scope(),
                calls.text(functionName), calls.text(alias.orEmpty()), calls.text(site)
            )
        }
        val column = values.arguments.singleOrNull() as? FirFunctionCall ?: return null
        if (column.callable()?.callableId?.asSingleFqName() != CompiledHelper.COLUMN.fqName) return null
        val owner = column.argumentList.arguments.getOrNull(0) ?: return null
        val fieldName = column.argumentList.arguments.getOrNull(1)?.stringLiteralValue() ?: return null
        val callSite = origin.compiledCallSiteId() ?: return null
        val shape = if (ordering == null) 0x0001_0006L else 0x0001_0007L
        return if (ordering == null) {
            calls.emit(
                origin,
                CompiledHelper.PROJECT_FUNCTION,
                scope(),
                owner,
                calls.text(fieldName),
                calls.text(functionName),
                calls.text(alias.orEmpty()),
                calls.text(callSite),
                calls.long(shape)
            )
        } else {
            calls.emit(
                origin,
                CompiledHelper.SORT_FUNCTION,
                scope(),
                owner,
                calls.text(fieldName),
                calls.text(functionName),
                calls.text(ordering),
                calls.text(callSite),
                calls.long(shape)
            )
        }
    }

}
