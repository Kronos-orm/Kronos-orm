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

package com.kotlinorm.beans.dsl

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem

/**
 * Collects expressions used by a window function `OVER (...)` clause.
 */
class KTableForWindow<T : KPojo>(
    val sourceBinding: SourceBinding? = null
) {
    val partitionByItems: MutableList<SqlExpr> = mutableListOf()
    val orderByItems: MutableList<SqlOrderingItem> = mutableListOf()

    fun partitionBy(vararg fields: Any?) {
        partitionByItems += fields.mapNotNull { it.toWindowExpr() }
    }

    /**
     * Add expressions to the window's `ORDER BY` clause.
     *
     * Accepts fields, SQL expressions, function expressions, or raw SQL strings. A
     * `Pair` supplies an explicit [SqlOrdering]; a bare value defaults to ascending
     * order. Expressions are bound through [sourceBinding] when this window belongs
     * to a derived or joined source, so projected fields refer to the correct columns.
     * Values that cannot be converted to a SQL expression are ignored, matching the
     * existing window DSL behavior.
     *
     * This ordering applies to rows within the window and is stored separately from
     * the query's top-level ordering.
     */
    fun sortedBy(vararg fields: Any?) = appendOrdering(fields, SqlOrdering.Asc)

    /** Order window rows descending by default while explicit pairs keep their own direction. */
    fun sortedByDescending(vararg fields: Any?) = appendOrdering(fields, SqlOrdering.Desc)

    /** Bind each item once, preserving the direction chosen by an explicit asc() or desc(). */
    private fun appendOrdering(fields: Array<out Any?>, default: SqlOrdering) {
        orderByItems += fields.mapNotNull { item ->
            val (value, direction) = when (item) {
                is Pair<*, *> -> item.first to (item.second as? SqlOrdering ?: default)
                else -> item to default
            }
            value.toWindowExpr()?.let { SqlOrderingItem(it, direction) }
        }
    }

    /** @deprecated Use [sortedBy] inside `over { ... }`. */
    @Deprecated("Use sortedBy", ReplaceWith("sortedBy(*fields)"))
    fun orderBy(vararg fields: Any?) = sortedBy(*fields)

    @Suppress("UNUSED")
    fun Any?.asc(): Pair<Any?, SqlOrdering> = this to SqlOrdering.Asc

    @Suppress("UNUSED")
    fun Any?.desc(): Pair<Any?, SqlOrdering> = this to SqlOrdering.Desc

    private fun Any?.toWindowExpr(): SqlExpr? =
        when (this) {
            is Field -> sourceBinding?.projectionColumn(this) ?: SqlExpr.Column(columnName = columnName)
            is SqlExpr -> sourceBinding?.bindExpr(this) ?: this
            is KronosFunctionExpr -> sourceBinding?.bindExpr(expr) ?: expr
            is String -> toRawSqlExpr()
            else -> null
        }
}
