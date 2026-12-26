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
import com.kotlinorm.compiler.fir.dsl.function.CompiledFunctionArguments
import com.kotlinorm.compiler.fir.dsl.function.columnArguments
import com.kotlinorm.compiler.fir.dsl.function.columnHelper
import com.kotlinorm.compiler.fir.dsl.function.compiledFunctionArguments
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
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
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
        val items = operands.items(expr).map { collectItem(it) ?: return null }
        return if (type == KTableForSelectClassId) compactSelection(items) else items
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
        }.let(::compactSelection)

    /**
     * A single unaliased field needs no label argument. Two columns can share
     * a row lookup only when both read the lambda parameter directly. Keep all
     * original calls if the shorter helper cannot represent the selection.
     */
    private fun compactSelection(items: List<FirFunctionCall>): List<FirFunctionCall> {
        if (items.size !in 1..2) return items
        val first = items.first()
        val left = first.projectedColumnArguments() ?: return items
        val call = if (items.size == 1) {
            if (left[3].stringLiteralValue() != "") return items
            calls.emit(first, CompiledHelper.PROJECT_FIELD, left[0], left[1], left[2], left[4])
        } else {
            projectPair(first, left, items.last())
        }
        return if (call == null) items else listOf(call)
    }

    /**
     * Reusing a captured owner or a property getter could drop an evaluation.
     * Keep each column's name, alias and site together in callback order.
     */
    private fun projectPair(
        first: FirFunctionCall,
        left: List<FirExpression>,
        second: FirFunctionCall
    ): FirFunctionCall? {
        val right = second.projectedColumnArguments() ?: return null
        val parameter = row?.symbol ?: return null
        if ((left[1] as? FirPropertyAccessExpression)?.callable() !== parameter ||
            (right[1] as? FirPropertyAccessExpression)?.callable() !== parameter
        ) return null
        return calls.emit(
            first, CompiledHelper.PROJECT_PAIR, left[0], left[1],
            left[2], left[3], left[4], right[2], right[3], right[4]
        )
    }

    /** Only calls emitted by compiledDirectColumnCall supply literal names, labels and sites. */
    private fun FirFunctionCall.projectedColumnArguments(): List<FirExpression>? =
        argumentList.arguments.takeIf {
            it.size == 6 && callable()?.callableId?.asSingleFqName() == CompiledHelper.PROJECT_COLUMN.fqName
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
        val column = item.columnHelper()?.columnArguments() ?: return null
        val site = origin.compiledCallSiteId() ?: return null
        val helper = if (ordering == null) CompiledHelper.PROJECT_COLUMN else CompiledHelper.SORT_COLUMN
        val shape = if (ordering == null) 0x0001_0002L else 0x0001_0003L
        return calls.emit(
            origin, helper, scope(), column.owner,
            calls.text(column.name), calls.text(ordering ?: alias.orEmpty()), calls.text(site), calls.long(shape)
        )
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
        val arguments = (item as? FirFunctionCall)?.compiledFunctionArguments() ?: return null
        val functionName = arguments.name.stringLiteralValue() ?: return null
        if (arguments.values.isEmpty() && ordering == null) {
            val site = origin.compiledCallSiteId() ?: return null
            return calls.emit(
                origin, CompiledHelper.PROJECT_NULLARY_FUNCTION, scope(),
                calls.text(functionName), calls.text(alias.orEmpty()), calls.text(site)
            )
        }
        return compiledUnaryFunction(origin, arguments, functionName, alias, ordering)
    }

    /**
     * A direct unary projection can read its column owner and label without materializing
     * an intermediate function expression. A wrapped label keeps the selector literal rules.
     */
    private fun compiledUnaryFunction(
        origin: FirExpression,
        arguments: CompiledFunctionArguments,
        functionName: String,
        alias: String?,
        ordering: String?
    ): FirFunctionCall? {
        val column = arguments.projectionColumn() ?: return null
        val callSite = origin.compiledCallSiteId() ?: return null
        // Both unary helpers take the same operand layout. The final text argument
        // carries the SELECT label or the explicit ORDER BY direction.
        val helper = if (ordering == null) CompiledHelper.PROJECT_FUNCTION else CompiledHelper.SORT_FUNCTION
        val shape = if (ordering == null) 0x0001_0006L else 0x0001_0007L
        return calls.emit(
            origin, helper, scope(), column.owner,
            calls.text(column.name), calls.text(functionName), calls.text(ordering ?: alias.orEmpty()),
            calls.text(callSite), calls.long(shape)
        )
    }

}
