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
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.functions.SqlWindowScope
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.resolveColumn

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
    // FIR records one ordered stream. Only dynamic callbacks that inspect the mutable
    // lists need independent projections of that stream. Sort-only scopes need neither.
    private var records: MutableList<ProjectionItem>? = null
    private var exposedFields: MutableList<Field>? = null
    private var exposedItems: MutableList<SqlSelectItem>? = null
    internal val projectionItems: MutableList<ProjectionItem>
        get() = records ?: (physicalSelection?.records() ?: ArrayList<ProjectionItem>(INITIAL_PROJECTION_CAPACITY)).also {
            records = it
            physicalSelection = null
        }

    /** Once exposed, keep the same mutable list and mirror subsequent DSL appends into it. */
    val fields: MutableList<Field>
        get() = exposedFields ?: projectionItems.mapNotNullTo(ArrayList<Field>()) {
            (it as? ProjectionItem.FieldItem)?.field
        }.also { exposedFields = it }

    /** Include the snapshot of scalar subqueries without executing their query again. */
    val selectItems: MutableList<SqlSelectItem>
        get() = exposedItems ?: projectionItems.mapNotNullTo(ArrayList<SqlSelectItem>()) {
            when (it) {
                is ProjectionItem.FieldItem -> null
                is ProjectionItem.SelectItemValue -> it.item
                is ProjectionItem.ScalarSubqueryValue -> it.item
            }
        }.also { exposedItems = it }

    /** Null lets the query derive fields directly from records unless a callback could edit them. */
    internal val fieldOverrides: List<Field>? get() = exposedFields
    internal val hasProjection: Boolean
        get() = when {
            physicalSelection != null -> !physicalSelection?.items.isNullOrEmpty()
            exposedFields == null && exposedItems == null -> !records.isNullOrEmpty()
            else -> fields.isNotEmpty() || selectItems.isNotEmpty()
        }

    /** Only a direct SELECT can finalize the column label here. GROUP BY and JOIN bind later. */
    internal var physicalSelection: PhysicalSelection? = null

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
     * Preserve the aggregate's result type for count().filter { ... }. A collection
     * inside the same projection keeps its own Kotlin filter and element receiver.
     */
    @Suppress("UNUSED_PARAMETER", "INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    fun <R> R.filter(predicate: KTableForCondition<T>.() -> Boolean?): R = this

    /** Aggregate ordering accepts multiple expressions and defaults bare fields to ascending. */
    @Suppress("UNUSED_PARAMETER")
    fun <R> R.orderBy(first: Any?, vararg rest: Any?): R = this

    /** Default aggregate ordering to descending while explicit asc()/desc() items remain authoritative. */
    @Suppress("UNUSED_PARAMETER")
    fun <R> R.orderByDesc(first: Any?, vararg rest: Any?): R = this

    @Suppress("UNUSED_PARAMETER")
    fun <R> R.withinGroup(first: Any?, vararg rest: Any?): R = this

    /** Shared destination for captured scalar operands and aggregate FILTER parameters. */
    internal var projectionSlots: SqlSlotBindings? = null
    internal var bindAggregateFilter: ((SqlExpr?, Map<String, Any?>, Map<String, Field>) -> SqlExpr?)? = null

    fun applySqlModifiers(
        function: KronosFunctionExpr,
        predicate: (KTableForCondition<T>.() -> Boolean?)?,
        ordering: List<SqlOrderingItem>,
        withinGroup: List<SqlOrderingItem>,
        window: SqlWindow?
    ): KronosFunctionExpr {
        val filter = predicate?.let {
            val condition = KTableForCondition<T>(sourceBinding)
            it.invoke(condition)
            resolveAggregateFilter(condition)
        }
        return function.copy(expr = modifiedExpression(function, filter, ordering, withinGroup, window))
    }

    /**
     * Import bindings before looking up the function AST. A cache hit must still transfer
     * the current values and Codec descriptors, including any slots from nested queries.
     */
    internal fun resolveAggregateFilter(condition: KTableForCondition<*>): SqlExpr {
        val predicate = requireNotNull(condition.sqlExpr) { "Aggregate filter requires a SQL predicate" }
        val slots = condition.compiledSqlSlots
        val imported = if (slots.isEmpty) predicate else {
            val target = requireNotNull(projectionSlots) { "Aggregate filter needs a query slot context" }
            target.importExpression(predicate, slots)
        }
        // The enclosing query can rename parameters that another clause has already used.
        val bind = bindAggregateFilter
        if (bind != null) return requireNotNull(bind(imported, condition.parameterValues, condition.parameterFields))
        require(condition.parameterValues.isEmpty()) { "Aggregate filter needs a query parameter context" }
        return imported
    }

    /** Construct the immutable syntax after FILTER and ordering have their final identities. */
    internal fun modifiedExpression(
        function: KronosFunctionExpr,
        filter: SqlExpr?,
        ordering: List<SqlOrderingItem>,
        withinGroup: List<SqlOrderingItem>,
        window: SqlWindow?
    ): SqlExpr {
        val aggregate = function.expr as SqlExpr.Function
        val modified = aggregate.copy(filter = filter, orderBy = ordering, withinGroup = withinGroup)
        return window?.let { SqlExpr.Window(modified, it) } ?: modified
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
        exposedFields?.add(property)
        projectionItems += ProjectionItem.FieldItem(property, column(property))
    }

    /**
     * Add a compiler-resolved source field while reusing its immutable SQL column node.
     * A literal DTO label may already have a complete SQL item. Resolve the current
     * field anyway, once per argument and in source order. Group keys and derived
     * sources can reuse the frozen column if its qualifier and physical name still match.
     */
    @PublishedApi
    internal fun addCompiledColumn(
        owner: KPojo,
        name: String,
        outputName: String,
        callSiteId: String,
        shapeCode: Long,
        candidate: SqlSelectItem.Expr? = null
    ) {
        val sourceField = compiledColumn(owner, name)
        val selected = if (outputName.isEmpty()) sourceField else sourceField.copy(name = outputName)
        // Finalize common columns once. A late duplicate or mixed projection rebuilds
        // query-local field records from the previous SQL nodes before appending this one.
        if (physicalSelection?.appendColumn(selected, candidate) == true) return
        exposedFields?.add(selected)
        projectionItems += ProjectionItem.FieldItem(
            field = selected,
            expr = compiledProjectionColumn(sourceField, callSiteId, shapeCode, candidate?.expr),
            outputName = outputName.ifEmpty { null }
        )
    }

    /**
     * Mirror [column] before looking up a cached SELECT or ORDER BY column. JOIN callbacks
     * have no single source binding, so the field carries its owner's current alias. A
     * derived query instead exports labels, while a plain table projects physical names.
     */
    internal fun compiledProjectionColumn(
        field: Field, site: String, shape: Long, candidate: SqlExpr? = null
    ): SqlExpr.Column {
        val binding = sourceBinding
        val bound = binding?.bindField(field) ?: field
        val qualifier = when {
            binding == null -> bound.tableName.takeIf { it.isNotBlank() }
            binding.derived -> binding.alias
            else -> null
        }
        val name = binding?.columnName(bound) ?: bound.columnName
        return candidate?.resolveColumn(qualifier, name) ?: CompiledSqlAstCache.column(site, shape, qualifier, name)
    }

    /**
     * Match the ordinary SQL function resolver's qualifier rules for both projection and
     * sorting. A physical single-table function such as ABS(score) has no qualifier.
     * A JOIN must retain owner identity and a derived query must use its exported label.
     */
    private inline fun <T> withBoundUnaryColumn(field: Field, build: (String?, String) -> T): T {
        val binding = sourceBinding
        val bound = binding?.bindField(field) ?: field
        val qualifier = when {
            binding?.alias != null -> binding.alias
            KronosFunctionExpressions.fieldArgumentsAreQualified() -> bound.tableName.takeIf { it.isNotBlank() }
            else -> null
        }
        val column = binding?.columnName(bound) ?: bound.columnName
        return build(qualifier, column)
    }

    /** Sorting uses the source-bound expression without a projection alias. */
    internal fun compiledUnaryFunction(field: Field, functionName: String, site: String, shape: Long): SqlExpr =
        withBoundUnaryColumn(field) { qualifier, column ->
            CompiledSqlAstCache.function(site, shape, qualifier, column, functionName)
        }

    /** Cache a unary SELECT item with its label while keeping its destination list query-local. */
    internal fun addCompiledFunction(
        owner: KPojo,
        name: String,
        functionName: String,
        outputName: String,
        callSiteId: String,
        shapeCode: Long
    ) {
        val alias = outputName.ifEmpty { functionName.lowercase() }
        val item = withBoundUnaryColumn(compiledColumn(owner, name)) { qualifier, column ->
            CompiledSqlAstCache.projectedFunction(callSiteId, shapeCode, qualifier, column, functionName, alias)
        }
        recordSelectItem(item)
    }

    /** Nullable SQL columns may participate in conditional projection comparisons. */
    @Suppress("UNUSED_PARAMETER")
    operator fun <T : Comparable<T>> T?.compareTo(other: T): Int = 0

    fun addFunction(function: KronosFunctionExpr) =
        addExpression(function.expr, function.alias ?: function.functionName.lowercase())

    /** Bind a projected SQL operand once, at the boundary where its output label is known. */
    internal fun addExpression(expression: SqlExpr, alias: String) {
        val expr = sourceBinding?.bindExpr(expression) ?: expression
        val item = SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = alias,
                expression = expr,
                scope = SqlSelectItemSourceScope.Aggregate
            )
        )
        recordSelectItem(item)
    }

    /** Preserve callback-visible items without materializing an auxiliary list for FIR. */
    internal fun recordSelectItem(item: SqlSelectItem) {
        if (item is SqlSelectItem.Expr && physicalSelection?.append(item) == true) return
        exposedItems?.add(item)
        projectionItems += ProjectionItem.SelectItemValue(item)
    }

    fun addRawSql(sql: String, alias: String? = null) {
        val item = rawSqlSelectItem(sql, alias)
        recordSelectItem(item)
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
        exposedItems?.add(item)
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

private const val INITIAL_PROJECTION_CAPACITY = 4
