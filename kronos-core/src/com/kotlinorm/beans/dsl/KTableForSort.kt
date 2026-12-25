/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.beans.dsl

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.functions.compiledColumn

/**
 * KTableForSort
 *
 * DSL Class of Kronos, which the compiler plugin use to generate the `order by` code.
 * @param T the type of the table
 */
class KTableForSort<T : KPojo>(
    sourceBinding: SourceBinding? = null,
    internal val defaultOrdering: SqlOrdering = SqlOrdering.Asc
) : KTableForSelect<T>(sourceBinding) {
    // A single ORDER BY key needs no mutable list unless a callback requests one.
    internal var singleSortItem: SortItem? = null
        private set
    private var items: MutableList<SortItem>? = null

    /** Once exposed, this exact list stays live through further DSL additions and removals. */
    val sortedItems: MutableList<SortItem>
        get() = items ?: ArrayList<SortItem>(2).also { list ->
            singleSortItem?.let(list::add)
            singleSortItem = null
            items = list
        }

    /** Promote the first key only when a second key is appended or the list is inspected. */
    private fun append(item: SortItem) {
        if (items == null && singleSortItem == null) singleSortItem = item
        else sortedItems.add(item)
    }

    /** Public callbacks may pass an explicit pair, a raw SQL string or a bare sort key. */
    fun addSortField(field: Any) {
        when (field) {
            is Pair<*, *> -> addOrdered(field.first, field.second as SqlOrdering)
            is String -> addExpressionSort(field.toRawSqlExpr(), defaultOrdering)
            else -> addOrdered(field, defaultOrdering)
        }
    }

    /** Compiled callbacks already know the direction. Avoid constructing and unpacking a Pair per key. */
    internal fun addOrdered(value: Any?, ordering: SqlOrdering) {
        when (value) {
            is SqlExpr -> addExpressionSort(value, ordering)
            is KSelectable<*> -> addSelectableSort(value, ordering)
            else -> addFieldSort(value as Field, ordering)
        }
    }

    /** Add one compiler-resolved field order without allocating a candidate column AST. */
    internal fun addCompiledColumn(
        owner: KPojo,
        name: String,
        ordering: SqlOrdering,
        callSiteId: String,
        shapeCode: Long
    ) {
        val sourceField = compiledColumn(owner, name)
        val expression = compiledProjectionColumn(sourceField, callSiteId, shapeCode)
        append(SortItem.FieldItem(sourceField, ordering, expression))
    }

    /** Cache a unary SQL function node while keeping the selected sort direction local. */
    internal fun addCompiledFunctionSort(
        owner: KPojo,
        name: String,
        functionName: String,
        direction: String,
        callSiteId: String,
        shapeCode: Long
    ) {
        val expression = compiledUnaryFunction(compiledColumn(owner, name), functionName, callSiteId, shapeCode)
        val ordering = when (direction) {
            "desc" -> SqlOrdering.Desc
            "asc" -> SqlOrdering.Asc
            else -> defaultOrdering
        }
        append(SortItem.ExpressionItem(expression, ordering))
    }

    fun addSortExpression(expression: SqlExpr, ordering: SqlOrdering = defaultOrdering) {
        addExpressionSort(expression, ordering)
    }

    fun addSortSubquery(query: KSelectable<*>, ordering: SqlOrdering = defaultOrdering) {
        addSelectableSort(query, ordering)
    }

    private fun addFieldSort(field: Field, ordering: SqlOrdering) {
        append(SortItem.FieldItem(field, ordering, column(field)))
    }

    private fun addExpressionSort(expression: SqlExpr, ordering: SqlOrdering) {
        append(SortItem.ExpressionItem(expression, ordering))
    }

    private fun addSelectableSort(query: KSelectable<*>, ordering: SqlOrdering) {
        append(SortItem.SelectableItem(query, ordering))
    }

    companion object {
        /**
         * Creates a KTable instance with the given KPojo object as the data source and applies the given block to it.
         *
         * @param T The type of the KPojo object.
         * @param block The block of code to be applied to the KTable instance.
         * @return The resulting KTable instance after applying the block.
         */
        fun <T : KPojo> T.afterSort(block: KTableForSort<T>.(T) -> Unit) =
            KTableForSort<T>().block(this)

        /** Build sort items with a default direction while explicit direction pairs override it. */
        fun <T : KPojo> T.afterSort(
            defaultOrdering: SqlOrdering,
            block: KTableForSort<T>.(T) -> Unit
        ) = KTableForSort<T>(defaultOrdering = defaultOrdering).block(this)

        fun <T : KPojo> T.afterSort(
            sourceBinding: SourceBinding?,
            block: KTableForSort<T>.(T) -> Unit
        ) = KTableForSort<T>(sourceBinding).block(this)

        /** Bind sort items to a derived source and choose the direction for bare fields. */
        fun <T : KPojo> T.afterSort(
            sourceBinding: SourceBinding?,
            defaultOrdering: SqlOrdering,
            block: KTableForSort<T>.(T) -> Unit
        ) = KTableForSort<T>(sourceBinding, defaultOrdering).block(this)
    }

    sealed class SortItem {
        abstract val ordering: SqlOrdering

        data class FieldItem(
            val field: Field,
            override val ordering: SqlOrdering,
            val expr: SqlExpr.Column? = null
        ) : SortItem()
        data class ExpressionItem(val expression: SqlExpr, override val ordering: SqlOrdering) : SortItem()
        data class SelectableItem(val query: KSelectable<*>, override val ordering: SqlOrdering) : SortItem()
    }
}
