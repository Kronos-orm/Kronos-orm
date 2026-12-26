/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.cache.DefaultSelectColumns
import com.kotlinorm.database.isFrozenLabel
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.sql.SelectBindings
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.utils.databaseBooleanLiteral
import kotlin.jvm.JvmInline

/** The context owns all query-local state. Planning requires no second per-query object. */
@JvmInline
internal value class SelectPlanner(
    private val context: SelectContext<*, *, *>
) {
    fun plan(dataSource: KronosDataSourceWrapper): SqlQueryPlan =
        plan(dataSource, totalCount = false)

    fun planTotalCount(dataSource: KronosDataSourceWrapper): SqlQueryPlan =
        plan(dataSource, totalCount = true)

    /**
     * Resolve projection aliases before ordering and preserve binding order across clauses.
     * The count plan shares the same filtering rules, but omits pagination, locks and ordering.
     */
    private fun plan(dataSource: KronosDataSourceWrapper, totalCount: Boolean): SqlQueryPlan {
        val bindings = context.snapshotBindings(forRender = false)
        val query = planStatement(dataSource, bindings, totalCount)
        return SqlQueryPlan(query, bindings.values, bindings.fields, bindings.boundSlots)
    }

    /**
     * Defer the wrappers for an unqualified table and single sort/group keys. Resolve their
     * expressions in the original order, including alias changes and any parameters added by
     * a nested query. A cache miss uses those exact inputs without invoking user code again.
     */
    fun planStatement(
        dataSource: KronosDataSourceWrapper,
        bindings: SelectBindings,
        totalCount: Boolean
    ): SqlQuery.Select {
        val select = selectItems(dataSource, bindings, totalCount)
        // Capture FROM before the dialect callback. A blank name still fails validation here.
        val source = resolveSource(dataSource, bindings)

        // The dialect can edit the order list. Bind a single expression before
        // WHERE but leave its SQL wrapper to a cache miss. An arbitrary List
        // may expose size reads, so only bypass the standard empty instance.
        val supplied = if (totalCount) emptyList() else sqlServerPageOrderItems(dataSource)
        val orders = context.orderByItems
        val resolveOrder = supplied == null && orders !== emptyList<SelectOrderItem>()
        val single = if (resolveOrder) orders.singleOrNull() else null
        val key = single?.orderExpression(select, dataSource, bindings)?.captureKey()
        val ordering = supplied ?: if (resolveOrder && orders.size > 1) {
            orderItems(orders, select, dataSource, bindings)
        } else emptyList()

        return finishStatement(select, source, single, key, ordering, totalCount, dataSource, bindings)
    }

    private fun resolveSource(dataSource: KronosDataSourceWrapper, bindings: SelectBindings): SqlTable? {
        val deferTable = !context.selectAll && context.sourceQuery == null && context.databaseName == null &&
            context.effectiveSourceAlias() == null && context.tableName.isNotBlank()
        return if (deferTable) null else table(dataSource, bindings)
    }

    /**
     * The ordinary projection, scalar ordering and count paths share one physical
     * lookup. Evaluate the remaining clauses after WHERE because a strategy can
     * change grouping, pagination or locking while producing its SQL literal.
     */
    private fun finishStatement(
        select: List<SqlSelectItem>,
        source: SqlTable?,
        single: SelectOrderItem?,
        key: SqlExpr?,
        ordering: List<SqlOrderingItem>,
        totalCount: Boolean,
        dataSource: KronosDataSourceWrapper,
        bindings: SelectBindings
    ): SqlQuery.Select {
        // All orders, including nested queries, have reserved their parameters.
        // Read the live flags once before a strategy or cursor can change them.
        val explicit = !context.selectAll
        val quantifier = if (context.distinct) SqlQuantifier.Distinct else null
        val predicate = where(dataSource, bindings)
        val grouping = context.grouping?.let { bindGrouping(it) }
        // A plain key cannot represent a quantified group, even if its expression is identical.
        val groupKey = if (grouping != null && grouping.quantifier == null) {
            (grouping.items.singleOrNull() as? SqlGroupingItem.Expr)?.item
        } else null
        val having = context.having?.let(context::bindExpr)
        val limit = context.limit.takeUnless { totalCount }
        val lock = context.lock.takeUnless { totalCount }

        // Cursor values, strategy fields and slots have already been resolved for this execution.
        if (canLookupPhysical(source, explicit, ordering, grouping, groupKey, having, lock)) {
            SelectQueryCache.findPhysical(
                context.tableName, select, predicate, groupKey, key, single?.ordering, quantifier, limit
            )?.let { return it }
        }
        return SelectQueryCache.assemble(
            explicit = explicit,
            quantifier = quantifier,
            select = select,
            from = source ?: physicalTable(null, context.tableName, null),
            where = predicate,
            groupBy = grouping,
            having = having,
            orderBy = if (single != null && key != null) listOf(single.materializeOrder(key)) else ordering,
            limit = limit,
            lock = lock
        )
    }

    private fun canLookupPhysical(
        source: SqlTable?,
        explicit: Boolean,
        ordering: List<SqlOrderingItem>,
        grouping: SqlGroup?,
        groupKey: SqlExpr?,
        having: SqlExpr?,
        lock: SqlLock?
    ): Boolean = source == null && explicit && ordering.isEmpty() && (grouping == null || groupKey != null) &&
        having == null && lock == null

    /**
     * Before a later strategy callback can change a caller-owned identifier list, capture
     * the same simple names as orderingItem and singleGroup. Generated keys are frozen
     * already. Preserve custom multipart references without flattening their boundaries.
     */
    private fun SqlExpr.captureKey(): SqlExpr {
        if (this !is SqlExpr.Column) return this
        if (tableName == null && qualifier == null && identifier.isFrozenLabel(columnName)) return this
        return if (hasSimpleIdentifiers()) snapshotColumn(tableName, columnName) else this
    }

    /** Keep the multi-key rewrite loop outside the ungrouped planning path. */
    private fun bindGrouping(group: SqlGroup): SqlGroup {
        val single = group.items.size == 1
        return group.mapGroupKeys { expression ->
            val bound = context.bindExpr(expression)
            if (single) bound.captureKey() else bound
        }
    }

    /** Keep collection mapping off the single-key path and preserve nested query binding order. */
    private fun orderItems(
        orders: List<SelectOrderItem>,
        select: List<SqlSelectItem>,
        dataSource: KronosDataSourceWrapper,
        bindings: SelectBindings
    ): List<SqlOrderingItem> =
        orders.map { it.materializeOrder(it.orderExpression(select, dataSource, bindings)) }

    /** A projected alias or a correlated source may supersede the originally emitted ordering. */
    private fun SelectOrderItem.materializeOrder(key: SqlExpr): SqlOrderingItem {
        val original = (this as? SelectOrderItem.FieldItem)?.syntax
        if (original != null && original.expr === key && original.ordering == ordering) return original
        return orderingItem(key, ordering)
    }

    /**
     * One explicit projection only requires binding its item. Leave the loops for wider
     * projections, count eligibility and pagination outside this path. A nested query
     * may modify source bindings, so check the cursor fields after materialization.
     */
    private fun selectItems(
        dataSource: KronosDataSourceWrapper,
        bindings: SelectBindings,
        totalCount: Boolean
    ): List<SqlSelectItem> {
        if (totalCount && canCountWithoutProjection()) return countProjection
        val visible = physicalProjection() ?: materializeProjection(dataSource, bindings)
        // A nested projection may have added cursor-only labels or changed aliases.
        return if (totalCount || context.cursorOnlySelectFields.isEmpty()) visible else appendCursorItems(visible)
    }

    private fun physicalProjection(): List<SqlSelectItem>? {
        val physical = context.physicalSelection ?: return null
        if (context.sourceQuery != null || context.effectiveSourceAlias() != null) return null
        return if (context.matchesSelection(physical)) physical.items else null
    }

    /** Keep mutable projection records and subquery materialization out of direct column selection. */
    private fun materializeProjection(
        dataSource: KronosDataSourceWrapper,
        bindings: SelectBindings
    ): List<SqlSelectItem> {
        val items = context.projectionItems
        if (context.selectAll || items.size != 1) return collectionProjection(dataSource, bindings, items)
        // A relation selected solely for cascading has no SQL expression.
        val item = items[0].materializeItem(dataSource, bindings) ?: return emptyList()
        return listOf(item)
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
        bindings: SelectBindings,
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
        bindings: SelectBindings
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
        bindings: SelectBindings
    ): SqlTable {
        context.sourceQuery?.let { query ->
            return SqlTable.Subquery(
                query = bindings.materialize(query, dataSource),
                alias = SqlTableAlias(context.sourceTableAlias ?: "q")
            )
        }
        return physicalTable(context.databaseName, context.tableName, context.effectiveSourceAlias())
    }

    /**
     * Read the strategy field after binding the user predicate. Soft deletion needs
     * only the column and dialect-specific false literal, never a generated time or
     * assignment value. Resolve the cursor last so a callback still observes its
     * original position relative to the dialect and the live field metadata.
     */
    private fun where(dataSource: KronosDataSourceWrapper, bindings: SelectBindings): SqlExpr? {
        val predicate = context.where?.let(context::bindExpr)
        val field = context.logicDeleteStrategy?.field
        if (field == null) {
            // An ordinary predicate needs no cursor materialization or conjunction.
            return if (context.cursorSpec == null) predicate else and(predicate, cursorCondition(bindings))
        }
        val active = SqlExpr.Binary(
            SqlExpr.Column(tableName = context.effectiveSourceAlias(), columnName = context.sourceColumnName(field)),
            SqlBinaryOperator.Equal,
            databaseBooleanLiteral(dataSource, field, false)
        )
        return and(and(predicate, active), cursorCondition(bindings))
    }

    /**
     * Construct a lexicographic seek predicate. Each alternative constrains earlier fields
     * to their cursor values and compares the next field using its own sorting direction.
     * Keep the original Field for every named parameter so conversion uses its metadata.
     */
    private fun cursorCondition(bindings: SelectBindings): SqlExpr? {
        val spec = context.cursorSpec ?: return null
        if (spec.cursor == null) return null
        val parameters = bindings.writableValues()
        val parameterFields = bindings.writableFields()
        require(context.orderByItems.isNotEmpty()) { "Cursor pagination requires orderBy()." }
        val template = cursorTemplate(parameters)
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

    /** A clause may be sorted again or receive new bindings after its first render. */
    private fun cursorTemplate(parameters: Map<String, Any?>): CursorConditionTemplate {
        val items = context.orderByItems
        val alias = context.effectiveSourceAlias()
        return context.cachedCursorCondition?.takeIf { cached ->
            cached.order === items && cached.alias == alias && cached.parameterNames.none { it in parameters }
        } ?: buildCursorConditionTemplate(parameters).also { context.cachedCursorCondition = it }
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
    private fun SelectOrderItem.orderExpression(
        selectItems: List<SqlSelectItem>,
        dataSource: KronosDataSourceWrapper,
        bindings: SelectBindings
    ): SqlExpr = when (this) {
        is SelectOrderItem.FieldItem ->
            selectItems.orderAliasExpr(field.name) ?: expr?.let(context::bindExpr) ?: field.toPlannerExpr()
        is SelectOrderItem.ExprItem -> context.bindExpr(expr)
        is SelectOrderItem.SelectableItem -> SqlExpr.Subquery(bindings.materialize(query, dataSource))
    }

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
                SqlSelectItemSourceScope.Selected -> CompiledSqlAstCache.column("orderAlias", 0L, null, outputName)
                else -> null
            }
        }
        return null
    }
}

/** Immutable per-planner SQL shape with current cursor values kept outside the syntax tree. */
internal class CursorConditionTemplate(
    val order: List<SelectOrderItem>,
    val alias: String?,
    val fields: List<SelectOrderItem.FieldItem>,
    val parameterNames: List<String>,
    val expression: SqlExpr
)
