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
    val sortedItems = mutableListOf<SortItem>()

    @Suppress("UNCHECKED_CAST", "UNUSED")
    fun addSortField(field: Any) {
        when (field) {
            is Pair<*, *> -> {
                val value = field.first
                val ordering = field.second as SqlOrdering
                when (value) {
                    is Field -> addFieldSort(value, ordering)
                    is SqlExpr -> addExpressionSort(value, ordering)
                    is KSelectable<*> -> addSelectableSort(value, ordering)
                    else -> addFieldSort(value as Field, ordering)
                }
            }

            is String -> {
                addExpressionSort(field.toRawSqlExpr(), defaultOrdering)
            }

            is SqlExpr -> {
                addExpressionSort(field, defaultOrdering)
            }

            is KSelectable<*> -> {
                addSelectableSort(field, defaultOrdering)
            }

            else -> {
                addFieldSort(field as Field, defaultOrdering)
            }
        }
    }

    fun addSortExpression(expression: SqlExpr, ordering: SqlOrdering = defaultOrdering) {
        addExpressionSort(expression, ordering)
    }

    fun addSortSubquery(query: KSelectable<*>, ordering: SqlOrdering = defaultOrdering) {
        addSelectableSort(query, ordering)
    }

    private fun addFieldSort(field: Field, ordering: SqlOrdering) {
        sortedItems.add(SortItem.FieldItem(field, ordering, column(field)))
    }

    private fun addExpressionSort(expression: SqlExpr, ordering: SqlOrdering) {
        sortedItems.add(SortItem.ExpressionItem(expression, ordering))
    }

    private fun addSelectableSort(query: KSelectable<*>, ordering: SqlOrdering) {
        sortedItems.add(SortItem.SelectableItem(query, ordering))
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
