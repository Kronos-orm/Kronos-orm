/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.cache.DefaultSelectColumns
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.utils.databaseBooleanLiteral
import com.kotlinorm.utils.execute
import kotlin.concurrent.Volatile

internal class SelectPlanner(
    private val context: SelectContext<*, *, *>
) {
    @Volatile
    private var cachedCursorCondition: CursorConditionTemplate? = null

    fun plan(dataSource: KronosDataSourceWrapper): SqlQueryPlan =
        plan(dataSource, totalCount = false)

    fun planTotalCount(dataSource: KronosDataSourceWrapper): SqlQueryPlan =
        plan(dataSource, totalCount = true)

    /**
     * Snapshot before running any nested query or dialect callback. A small filter only
     * needs name lookups, so copy its references without creating two hash tables.
     * Patches, nested queries and cursor predicates each request writable storage before
     * appending names. Repeated requests share the same maps and suffix counter.
     */
    private class Bindings(context: SelectContext<*, *, *>) {
        val slots = context.compiledSqlSlots.detachedCopy()
        var values = context.capturedValues.snapshot()
            private set
        var fields = context.capturedFields.snapshot()
            private set
        private var counter: MutableMap<String, Int>? = null

        init {
            if (context.appliedPatches.isNotEmpty()) writableValues().putAll(context.appliedPatches)
        }

        /** Keep the original encounter order, including entries whose value is null. */
        private fun <T> Map<String, T>.snapshot(): Map<String, T> = when (size) {
            0 -> emptyMap()
            1 -> toMap()
            2 -> TwoBindings(entries.iterator())
            else -> LinkedHashMap(this)
        }

        /** Only reuse a map allocated for this plan. Never mutate a callback's original map. */
        fun writableValues(): MutableMap<String, Any?> =
            values.editable().also { values = it }

        /** Fields and values may have different sizes, especially for user-supplied parameters. */
        fun writableFields(): MutableMap<String, Field> =
            fields.editable().also { fields = it }

        /** Small standard maps can be read-only on Native. Expand them before editing. */
        private fun <T> Map<String, T>.editable(): MutableMap<String, T> =
            if (size > 1 && this is LinkedHashMap) this else LinkedHashMap(this)

        /** Projection, source and ordering subqueries all write to the same namespace. */
        fun materialize(query: KSelectable<*>, dataSource: KronosDataSourceWrapper): SqlQuery {
            val names = counter ?: mutableMapOf<String, Int>().also { counter = it }
            return query.materializeSqlQuery(
                writableValues(), names, dataSource, writableFields(), slots
            )
        }
    }

    /**
     * Capture a range's two bindings directly. Map.Entry is a live view on the builder,
     * so retaining the entries themselves would allow subsequent edits to change a plan.
     * Only enumeration (e.g. importing a subquery) needs a complete ordered entry set.
     */
    private class TwoBindings<T>(source: Iterator<Map.Entry<String, T>>) : AbstractMap<String, T>() {
        private val firstName: String
        private val firstValue: T
        private val secondName: String
        private val secondValue: T

        init {
            // Capture the key and value before advancing an iterator that may reuse its entry.
            val first = source.next()
            firstName = first.key
            firstValue = first.value
            val second = source.next()
            secondName = second.key
            secondValue = second.value
        }

        override val size: Int get() = 2
        override fun containsKey(key: String): Boolean = key == firstName || key == secondName
        override fun get(key: String): T? = when (key) {
            firstName -> firstValue
            secondName -> secondValue
            else -> null
        }

        override val entries: Set<Map.Entry<String, T>>
            get() = mapOf(firstName to firstValue, secondName to secondValue).entries
    }

    /**
     * Resolve projection aliases before ordering and preserve binding order across clauses.
     * The count plan shares the same filtering rules, but omits pagination, locks and ordering.
     */
    private fun plan(dataSource: KronosDataSourceWrapper, totalCount: Boolean): SqlQueryPlan {
        val bindings = Bindings(context)
        val selectItems = selectItems(dataSource, bindings, totalCount)
        val fromTable = table(dataSource, bindings)
        // Ordering subqueries can reserve parameters before WHERE and GROUP BY are bound.
        val orderByItems = if (totalCount) emptyList() else orderItems(selectItems, dataSource, bindings)
        val query = SelectQueryCache.assemble(
            explicit = !context.selectAll,
            quantifier = if (context.distinct) SqlQuantifier.Distinct else null,
            select = selectItems,
            from = fromTable,
            where = where(dataSource, bindings),
            groupBy = groupBy(),
            having = context.having?.let(context::bindExpr),
            orderBy = orderByItems,
            limit = context.limit.takeUnless { totalCount },
            lock = context.lock.takeUnless { totalCount }
        )

        return SqlQueryPlan(
            query,
            bindings.values,
            bindings.fields,
            bindings.slots.takeUnless { it.isEmpty }
        )
    }

    /** Resolve grouping expressions only after WHERE has finished establishing source aliases. */
    private fun groupBy(): SqlGroup? {
        val groups = context.groupByItems
        if (groups.isEmpty()) return null
        // Grouped aggregate workloads commonly have one key. Avoid the mapped-list
        // iterator and result container while retaining the exact expression binder.
        if (groups.size == 1) {
            return singleGroup(context.bindExpr(groups[0]))
        }
        return SqlGroup(items = groups.map { SqlGroupingItem.Expr(context.bindExpr(it)) })
    }

    /**
     * Keep the main plan independent of the collection loops for wider ordering lists.
     * SQL Server may supply its own deterministic ordering before any user items are mapped.
     * A single key needs only a singleton list, and an empty order has no items to allocate.
     */
    private fun orderItems(
        selectItems: List<SqlSelectItem>,
        dataSource: KronosDataSourceWrapper,
        bindings: Bindings
    ): List<SqlOrderingItem> {
        sqlServerPageOrderItems(dataSource)?.let { return it }
        val items = context.orderByItems
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) return listOf(items[0].toOrderingItem(selectItems, dataSource, bindings))
        return items.map { it.toOrderingItem(selectItems, dataSource, bindings) }
    }

    /**
     * One explicit projection only requires binding its item. Leave the loops for wider
     * projections, count eligibility and pagination outside this path. A nested query
     * may modify source bindings, so check the cursor fields after materialization.
     */
    private fun selectItems(
        dataSource: KronosDataSourceWrapper,
        bindings: Bindings,
        totalCount: Boolean
    ): List<SqlSelectItem> {
        if (totalCount && canCountWithoutProjection()) return countProjection
        val physical = context.physicalSelection
        if (physical != null && context.sourceQuery == null && context.effectiveSourceAlias() == null &&
            physical.matchesFields(context.selectedFields)
        ) {
            return if (totalCount || context.cursorOnlySelectFields.isEmpty()) physical.items
            else appendCursorItems(physical.items)
        }
        val items = context.projectionItems
        val visible = if (!context.selectAll && items.size == 1) {
            // A relation selected solely for cascading has no SQL expression.
            val item = items[0].materializeItem(dataSource, bindings)
            if (item == null) emptyList() else listOf(item)
        } else {
            collectionProjection(dataSource, bindings, items)
        }
        if (totalCount || context.cursorOnlySelectFields.isEmpty()) return visible
        return appendCursorItems(visible)
    }

    /** Distinct rows and computed outputs can affect cardinality and must keep their projection. */
    private fun canCountWithoutProjection(): Boolean {
        if (context.distinct) return false
        if (context.selectAll) return true
        context.physicalSelection?.let { return it.fields.size == it.items.size }
        return context.projectionItems.all { it is KTableForSelect.ProjectionItem.FieldItem }
    }

    /** Cursor-only labels are additional outputs of row fetching, never of the count query. */
    private fun appendCursorItems(visible: List<SqlSelectItem>): List<SqlSelectItem> =
        visible + context.cursorOnlySelectFields.map { (field, alias) -> field.toCursorOnlySelectItem(alias) }

    /**
     * Default columns and explicit lists both preserve declaration order. Cached physical
     * columns are reusable only for an unqualified table. Derived and correlated sources
     * must bind names against the current query, even when their fields are unchanged.
     */
    private fun collectionProjection(
        dataSource: KronosDataSourceWrapper,
        bindings: Bindings,
        items: List<KTableForSelect.ProjectionItem>
    ): List<SqlSelectItem> {
        if (context.selectAll) {
            val columns = context.defaultSelectColumns
            if (columns is DefaultSelectColumns && context.sourceQuery == null && context.effectiveSourceAlias() == null) {
                return columns.selectItems(::physicalColumn)
            }
            return columns.map { it.toPlannerSelectItem() }
        }

        // Each explicit subquery shares the same parameter namespace with the enclosing plan.
        if (items.isEmpty()) return context.selectedFields.map { it.toPlannerSelectItem() }
        return items.mapNotNullTo(ArrayList<SqlSelectItem>(items.size)) { it.materializeItem(dataSource, bindings) }
    }

    /**
     * Rebind every explicit item against this plan's current source. A field
     * requested solely for cascading is absent from selectedFields. Expressions
     * and scalar subqueries participate in the same alias and parameter scopes
     * regardless of whether they are the only projected item.
     */
    private fun KTableForSelect.ProjectionItem.materializeItem(
        dataSource: KronosDataSourceWrapper,
        bindings: Bindings
    ): SqlSelectItem? = when (this) {
        is KTableForSelect.ProjectionItem.FieldItem ->
            field.takeIf { it in context.selectedFields }?.toPlannerSelectItem(expr?.let(context::bindExpr), outputName)
        is KTableForSelect.ProjectionItem.SelectItemValue -> context.bindSelectItem(item)
        is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> {
            // Apply the row limit after nested bindings have joined the outer namespace.
            val nested = bindings.materialize(query, dataSource).let(terminal::applyTo)
            scalarSubqueryItem(nested, alias)
        }
    }

    private fun scalarSubqueryItem(query: SqlQuery, alias: String): SqlSelectItem.Expr {
        val expr = SqlExpr.Subquery(query)
        return SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = alias,
                expression = expr,
                scope = SqlSelectItemSourceScope.Selected
            )
        )
    }

    /** An ordinary table uses the physical column as the source and the property as its label. */
    private fun physicalColumn(name: String, column: String): SqlSelectItem.Expr {
        val expr = SqlExpr.Column(columnName = column)
        val alias = name.takeIf { it != column }
        return columnItem(expr, alias, name, SqlSelectItemSource(null, column, identifier = expr.identifier))
    }

    /**
     * Rebind explicit projections to the current query. A derived table exposes output
     * labels instead of physical names. Explicit aliases take priority in either scope.
     */
    private fun Field.toPlannerSelectItem(
        exprOverride: SqlExpr? = null,
        resolvedOutputName: String? = null
    ): SqlSelectItem.Expr {
        val expr = exprOverride ?: toPlannerExpr()
        val sourceOutputName = if (context.sourceQuery != null) {
            context.sourceColumnName(this)
        } else {
            name.ifBlank { context.sourceColumnName(this) }
        }
        val outputName = resolvedOutputName ?: sourceOutputName
        val alias = when {
            outputName != sourceOutputName -> outputName
            context.sourceQuery != null -> null
            name != columnName -> name
            else -> null
        }
        // Direct scalar and constructor projections use the same physical column on each
        // invocation. Key its metadata by both labels, including the absence of AS.
        if (context.sourceQuery == null && context.effectiveSourceAlias() == null &&
            expr is SqlExpr.Column && expr.tableName == null && expr.columnName == columnName &&
            expr.hasSimpleIdentifiers() && (alias != null || outputName == columnName)
        ) {
            return projectedColumn(expr.columnName, alias)
        }
        val source = SqlSelectItemSource(context.effectiveSourceAlias(), context.sourceColumnName(this))
        return columnItem(expr, alias, alias ?: outputName, source)
    }

    /** Cursor-only columns carry source metadata but must not become user-visible order aliases. */
    private fun Field.toCursorOnlySelectItem(alias: String): SqlSelectItem.Expr {
        val expr = toPlannerExpr()
        return SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = alias,
                expression = expr,
                scope = SqlSelectItemSourceScope.Selected,
                source = SqlSelectItemSource(
                    tableName = context.effectiveSourceAlias(),
                    columnName = context.sourceColumnName(this)
                ),
                userReferenceable = false
            )
        )
    }

    private fun Field.toPlannerExpr(): SqlExpr =
        SqlExpr.Column(
            tableName = context.effectiveSourceAlias(),
            columnName = context.sourceColumnName(this)
        )

    /**
     * Preserve structured names even when the table or database contains a literal dot.
     * For an unqualified source the physical name is already canonical, so no intermediate
     * parts array, join buffer or second copy of the identifier is necessary.
     */
    private fun table(
        dataSource: KronosDataSourceWrapper,
        bindings: Bindings
    ): SqlTable {
        context.sourceQuery?.let { query ->
            return SqlTable.Subquery(
                query = bindings.materialize(query, dataSource),
                alias = SqlTableAlias(context.sourceTableAlias ?: "q")
            )
        }
        return physicalTable(context.databaseName, context.tableName, context.effectiveSourceAlias())
    }

    /** Rebind user filters and combine soft-delete and cursor predicates without mutating the source. */
    private fun where(dataSource: KronosDataSourceWrapper, bindings: Bindings): SqlExpr? {
        var where = context.where?.let(context::bindExpr)
        context.logicDeleteStrategy?.execute(defaultValue = false) { field, _ ->
            val logicDeleteExpression = SqlExpr.Binary(
                SqlExpr.Column(
                    tableName = context.effectiveSourceAlias(),
                    columnName = context.sourceColumnName(field)
                ),
                SqlBinaryOperator.Equal,
                databaseBooleanLiteral(dataSource, field, false)
            )
            where = and(where, logicDeleteExpression)
        }
        return and(where, cursorCondition(bindings))
    }

    /**
     * Construct a lexicographic seek predicate. Each alternative constrains earlier fields
     * to their cursor values and compares the next field using its own sorting direction.
     * Keep the original Field for every named parameter so conversion uses its metadata.
     */
    private fun cursorCondition(bindings: Bindings): SqlExpr? {
        val spec = context.cursorSpec ?: return null
        if (spec.cursor == null) return null
        val parameters = bindings.writableValues()
        val parameterFields = bindings.writableFields()
        require(context.orderByItems.isNotEmpty()) { "Cursor pagination requires orderBy()." }
        // A clause can be sorted again after a first render. Reuse a local template only
        // while the order snapshot and effective source alias still match. Avoid allocating
        // a lock for every SELECT, including queries which never use a cursor.
        val items = context.orderByItems
        val alias = context.effectiveSourceAlias()
        val template = cachedCursorCondition?.takeIf { cached ->
            cached.order === items && cached.alias == alias && cached.parameterNames.none { it in parameters }
        } ?: buildCursorConditionTemplate(parameters).also { cachedCursorCondition = it }
        for ((index, item) in template.fields.withIndex()) {
            require(spec.values.containsKey(item.field.name)) {
                "Cursor token is missing orderBy field '${item.field.name}'."
            }
            val value = spec.values[item.field.name]
                ?: error("Cursor token contains null for orderBy field '${item.field.name}', which is not supported.")
            val parameterName = template.parameterNames[index]
            parameters[parameterName] = value
            parameterFields[parameterName] = item.field
        }
        return template.expression
    }

    /**
     * Allocate names after nested queries and patches have claimed their bindings. The
     * cursor must never overwrite an ordinary parameter named after an ordering column.
     * Each key contributes a comparison and equalities for all preceding positions.
     */
    private fun buildCursorConditionTemplate(reserved: Map<String, Any?>): CursorConditionTemplate {
        val fields = context.orderByItems.map { item ->
            require(item is SelectOrderItem.FieldItem) { "Cursor pagination requires field-based orderBy items." }
            item
        }
        val sourceAlias = context.effectiveSourceAlias()
        val parameterNames = ArrayList<String>(fields.size)
        for ((index, item) in fields.withIndex()) {
            val name = item.field.name
            val duplicate = fields.indices.any { it != index && fields[it].field.name == name }
            val base = if (duplicate) "cursor_${name}_$index" else "cursor_$name"
            var candidate = base
            var suffix = 0
            while (candidate in reserved || candidate in parameterNames) candidate = "$base@${++suffix}"
            parameterNames.add(candidate)
        }
        val expressions = fields.map { item ->
            item.expr ?: SqlExpr.Column(
                tableName = sourceAlias,
                columnName = context.sourceColumnName(item.field)
            )
        }
        // The single-key case has no equality prefix and no OR alternatives.
        if (fields.size == 1) {
            val field = fields.single()
            val column = expressions.single()
            val condition = cursorComparison(column, field.ordering, parameterNames.single())
            return CursorConditionTemplate(context.orderByItems, sourceAlias, fields, parameterNames, condition)
        }
        val parameters = parameterNames.map { SqlExpr.Parameter(SqlParameter.Named(it)) }
        val equalities = fields.indices.map { index ->
            SqlExpr.Binary(expressions[index], SqlBinaryOperator.Equal, parameters[index])
        }
        val alternatives = ArrayList<SqlExpr>(fields.size)
        for (index in fields.indices) {
            var branch: SqlExpr = SqlExpr.Binary(
                expressions[index],
                if (fields[index].ordering == SqlOrdering.Desc) SqlBinaryOperator.LessThan
                else SqlBinaryOperator.GreaterThan,
                parameters[index]
            )
            for (previousIndex in 0 until index) {
                branch = SqlExpr.Binary(equalities[previousIndex], SqlBinaryOperator.And, branch)
            }
            alternatives += branch
        }
        val expression = alternatives.reduce { left, right -> SqlExpr.Binary(left, SqlBinaryOperator.Or, right) }
        return CursorConditionTemplate(context.orderByItems, sourceAlias, fields, parameterNames, expression)
    }

    private fun and(left: SqlExpr?, right: SqlExpr?): SqlExpr? =
        when {
            left == null -> right
            right == null -> left
            else -> SqlExpr.Binary(left, SqlBinaryOperator.And, right)
        }

    /** SQL Server requires deterministic ordering for OFFSET. Use a primary key only if the caller supplied no order. */
    private fun sqlServerPageOrderItems(dataSource: KronosDataSourceWrapper): List<SqlOrderingItem>? {
        if (dataSource === NoneDataSourceWrapper) return null
        if (dataSource.dbType != DBType.Mssql) return null
        val limit = context.limit ?: return null
        if (limit.offset == null || context.orderByItems.isNotEmpty()) return null
        val primaryKey = context.primaryKey
            ?: error("SQL Server page() requires orderBy() when no primary key is available for deterministic ordering.")
        return listOf(
            SqlOrderingItem(
                expr = SqlExpr.Column(
                    tableName = context.effectiveSourceAlias(),
                    columnName = context.sourceColumnName(primaryKey)
                ),
                ordering = SqlOrdering.Asc
            )
        )
    }

    /** Prefer a visible projection alias, otherwise bind the source expression or nested query in this plan. */
    private fun SelectOrderItem.toOrderingItem(
        selectItems: List<SqlSelectItem>,
        dataSource: KronosDataSourceWrapper,
        bindings: Bindings
    ): SqlOrderingItem =
        orderingItem(
            expr = when (this) {
                is SelectOrderItem.FieldItem -> selectItems.orderAliasExpr(field.name) ?: expr?.let(context::bindExpr) ?: field.toPlannerExpr()
                is SelectOrderItem.ExprItem -> context.bindExpr(expr)
                is SelectOrderItem.SelectableItem ->
                    SqlExpr.Subquery(
                        bindings.materialize(query, dataSource)
                    )
            },
            direction = ordering
        )

    /**
     * Stop at the first referenceable label, including a physical source match. A later
     * computed label must never shadow it. Scan directly without creating a sequence
     * pipeline and intermediate iterators for each ordering field.
     */
    private fun List<SqlSelectItem>.orderAliasExpr(outputName: String): SqlExpr? {
        for (index in indices) {
            val metadata = (this[index] as? SqlSelectItem.Expr)?.metadata ?: continue
            if (metadata.outputName != outputName || !metadata.userReferenceable) continue
            return when (metadata.scope) {
                SqlSelectItemSourceScope.Aggregate,
                SqlSelectItemSourceScope.Window,
                SqlSelectItemSourceScope.Selected -> SqlExpr.Column(columnName = outputName)
                else -> null
            }
        }
        return null
    }
}

/** Immutable per-planner SQL shape with current cursor values kept outside the syntax tree. */
private class CursorConditionTemplate(
    val order: List<SelectOrderItem>,
    val alias: String?,
    val fields: List<SelectOrderItem.FieldItem>,
    val parameterNames: List<String>,
    val expression: SqlExpr
)
