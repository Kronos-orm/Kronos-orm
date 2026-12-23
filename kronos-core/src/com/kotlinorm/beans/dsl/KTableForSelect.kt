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

import com.kotlinorm.orm.select.ScalarSubqueryTerminal
import com.kotlinorm.functions.SqlWindowScope
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope

/**
 * KTable
 *
 * DSL Class of Kronos, which the compiler plugin use to generate the `select` code.
 * to add Fields, you can use following:
 * 1. `[it.<field1>, it.<field2>]`
 * 2. `[it.<field1>, it.<field2>.alias("<alias>")]`
 * 3. `addField(Field(columnName, optionalName))`
 * 4. `Field(columnName, optionalName).setAlias("<alias>")`
 * 5. `count(it.<field>)` or `count(1)` or `count(it.<field>).alias("<alias>")`
 *
 * @param T the type of the table
 */
open class KTableForSelect<T : KPojo>(
    val sourceBinding: SourceBinding? = null
) : SqlWindowScope {
    val fields: MutableList<Field> = mutableListOf()
    val selectItems: MutableList<SqlSelectItem> = mutableListOf()
    // Start small for scalar and short explicit projections. Grow normally for wider queries.
    internal val projectionItems: MutableList<ProjectionItem> = ArrayList(4)

    @Suppress("UNUSED_PARAMETER")
    operator fun get(vararg fields: Any?): Unit = Unit

    operator fun Any?.plus(@Suppress("UNUSED_PARAMETER") other: Any?): Any? = null

    operator fun Any?.minus(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    operator fun Any?.times(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    operator fun Any?.div(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    operator fun Any?.rem(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    /**
     * Overloaded operator function that minus two objects of type Any?.
     *
     * @param other the object to be added to this object.
     * @return an integer value of 1.
     */
    operator fun KPojo?.minus(@Suppress("UNUSED_PARAMETER") other: Any?) = this

    /**
     * Sets an alias for the given object.
     *
     * @param alias the alias to set for the object
     * @return the provided alias
     */
    @Suppress("UNUSED")
    fun Field.alias(@Suppress("UNUSED_PARAMETER") alias: String): Field = this

    @Suppress("UNUSED")
    fun KronosFunctionExpr.alias(alias: String): KronosFunctionExpr = copy(alias = alias)

    @Suppress("UNUSED")
    fun SqlExpr.alias(alias: String): KronosFunctionExpr = KronosFunctionExpr(this, "expr", alias)

    @Suppress("UNUSED")
    infix fun <R> R.alias(@Suppress("UNUSED_PARAMETER") alias: String): R = this

    /**
     * Adds a SQL window `OVER (...)` clause to a function expression.
     */
    @Suppress("UNUSED")
    fun <R> R.over(block: KTableForWindow<T>.() -> Unit): R {
        KTableForWindow<T>(sourceBinding).block()
        return this
    }

    @Suppress("UNUSED")
    fun Any?.desc(): Pair<Any?, SqlOrdering> =
        sortPair(SqlOrdering.Desc)

    @Suppress("UNUSED")
    fun Any?.asc(): Pair<Any?, SqlOrdering> =
        sortPair(SqlOrdering.Asc)

    private fun Any?.sortPair(ordering: SqlOrdering): Pair<Any?, SqlOrdering> {
        return (this.takeUnless { it is String } ?: this.toString().toRawSqlExpr()) to ordering
    }

    /**
     * Preserve the result type of count().filter { ... }. A nested Invoice().filter { it.id == id }
     * must resolve to the entity query extension, whose predicate supplies the inner row.
     */
    @Suppress("UNUSED_PARAMETER", "INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    fun <R> R.filter(predicate: KTableForCondition<T>.() -> Boolean?): R = this

    @Suppress("UNUSED_PARAMETER")
    fun <R> R.sortedBy(first: Any?, vararg rest: Any?): R = this

    /** Default aggregate ordering to descending while explicit asc()/desc() items remain authoritative. */
    @Suppress("UNUSED_PARAMETER")
    fun <R> R.sortedByDescending(first: Any?, vararg rest: Any?): R = this

    /** @deprecated Use [sortedBy] for aggregate ordering. */
    @Deprecated("Use sortedBy", ReplaceWith("sortedBy(first, *rest)"))
    fun <R> R.orderBy(first: Any?, vararg rest: Any?): R = sortedBy(first, *rest)

    @Suppress("UNUSED_PARAMETER")
    fun <R> R.withinGroup(first: Any?, vararg rest: Any?): R = this

    internal var bindAggregateFilter: ((SqlExpr?, Map<String, Any?>, Map<String, Field>) -> SqlExpr?)? = null

    fun applySqlModifiers(
        function: KronosFunctionExpr,
        predicate: (KTableForCondition<T>.() -> Boolean?)?,
        ordering: List<SqlOrderingItem>,
        withinGroup: List<SqlOrderingItem>,
        window: SqlWindow?
    ): KronosFunctionExpr {
        val aggregate = function.expr as SqlExpr.Function
        val filter = predicate?.let {
            val condition = KTableForCondition<T>(sourceBinding)
            it.invoke(condition)
            requireNotNull(condition.sqlExpr) { "Aggregate filter requires a SQL predicate" }
            val bind = bindAggregateFilter
            if (bind != null) requireNotNull(bind(condition.sqlExpr, condition.parameterValues, condition.parameterFields)) else {
                require(condition.parameterValues.isEmpty()) { "Aggregate filter needs a query parameter context" }
                condition.sqlExpr
            }
        }
        val modified = aggregate.copy(filter = filter, orderBy = ordering, withinGroup = withinGroup)
        return function.copy(expr = window?.let { SqlExpr.Window(modified, it) } ?: modified)
    }

    fun column(field: Field, tableName: String? = field.tableName): SqlExpr.Column =
        sourceBinding?.projectionColumn(field)
            ?: SqlExpr.Column(tableName = tableName?.takeIf { it.isNotBlank() }, columnName = field.columnName)

    /**
     * Adds a field to the collection of fields.
     *
     * @param property the field to be added
     */
    @Suppress("MemberVisibilityCanBePrivate")
    fun addField(property: Field) {
        fields += property
        projectionItems += ProjectionItem.FieldItem(property, column(property))
    }

    /** Nullable SQL columns may participate in conditional projection comparisons. */
    @Suppress("UNUSED_PARAMETER")
    operator fun <T : Comparable<T>> T?.compareTo(other: T): Int = 0

    fun addFunction(function: KronosFunctionExpr) {
        val alias = function.alias ?: function.functionName.lowercase()
        val expr = sourceBinding?.bindExpr(function.expr) ?: function.expr
        val item = SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = alias,
                expression = expr,
                scope = SqlSelectItemSourceScope.Aggregate
            )
        )
        selectItems += item
        projectionItems += ProjectionItem.SelectItemValue(item)
    }

    fun addRawSql(sql: String, alias: String? = null) {
        val item = rawSqlSelectItem(sql, alias)
        selectItems += item
        projectionItems += ProjectionItem.SelectItemValue(item)
    }

    fun addScalarSubquery(query: KSelectable<*>, alias: String) {
        addScalarSubquery(query, alias, ScalarSubqueryTerminal.NONE)
    }

    /**
     * Keep the projection snapshot and the parameterized query in sync. Store the
     * terminal separately so building a projection never limits the caller's query.
     */
    internal fun addScalarSubquery(query: KSelectable<*>, alias: String, terminal: ScalarSubqueryTerminal) {
        val expr = SqlExpr.Subquery(terminal.applyTo(query.toSqlQuery()))
        val item = SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = alias,
                expression = expr,
                scope = SqlSelectItemSourceScope.Selected
            )
        )
        selectItems += item
        projectionItems += ProjectionItem.ScalarSubqueryValue(query, alias, item, terminal)
    }

    fun Field.setAlias(alias: String): Field {
        this.name = alias
        return this
    }

    companion object {
        /**
         * Creates a KTable instance with the given KPojo object as the data source and applies the given block to it.
         *
         * @param T The type of the KPojo object.
         * @param block The block of code to be applied to the KTable instance.
         * @return The resulting KTable instance after applying the block.
         */
        fun <T : KPojo> T.afterSelect(block: KTableForSelect<T>.(T) -> Unit) = KTableForSelect<T>().block(this)

        fun <T : KPojo> T.afterSelect(
            sourceBinding: SourceBinding?,
            block: KTableForSelect<T>.(T) -> Unit
        ) = KTableForSelect<T>(sourceBinding).block(this)
    }

    internal sealed class ProjectionItem {
        data class FieldItem(
            val field: Field,
            val expr: SqlExpr.Column? = null,
            val outputName: String? = null
        ) : ProjectionItem()
        data class SelectItemValue(val item: SqlSelectItem) : ProjectionItem()
        data class ScalarSubqueryValue(
            val query: KSelectable<*>,
            val alias: String,
            val item: SqlSelectItem,
            val terminal: ScalarSubqueryTerminal
        ) : ProjectionItem()
    }
}

internal fun rawSqlSelectItem(sql: String, alias: String? = null): SqlSelectItem.Expr {
    val expr = sql.toRawSqlExpr()
    return SqlSelectItem.Expr(
        expr = expr,
        alias = alias,
        metadata = alias?.let {
            SqlSelectItemAliasMetadata(
                outputName = it,
                expression = expr,
                scope = SqlSelectItemSourceScope.Selected,
                userReferenceable = true
            )
        }
    )
}

internal fun String.toRawSqlExpr(): SqlExpr =
    when {
        toIntOrNull() != null -> SqlExpr.NumberLiteral(this)
        toDoubleOrNull() != null -> SqlExpr.NumberLiteral(this)
        equals("true", ignoreCase = true) || equals("false", ignoreCase = true) -> SqlExpr.BooleanLiteral(toBoolean())
        equals("null", ignoreCase = true) -> SqlExpr.NullLiteral
        else -> SqlExpr.UnsafeRaw(this)
    }
