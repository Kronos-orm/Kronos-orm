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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import kotlin.jvm.JvmName
import kotlin.jvm.JvmSynthetic

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.KronosQueryTask.Companion.toKronosQueryTask
import com.kotlinorm.database.renderForCore
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.QueryType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeSelectClause
import com.kotlinorm.orm.pagination.Cursor
import com.kotlinorm.orm.pagination.CursorPageField
import com.kotlinorm.orm.pagination.CursorPageQuery
import com.kotlinorm.orm.pagination.OffsetPageQuery
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.pagination.checkedCursorFetchSize
import com.kotlinorm.orm.pagination.checkedPageOffset
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * The JVM compiler can prove that an immediate terminal cannot observe the source
 * value snapshot. Reuse the otherwise null callback slot so the public constructor
 * and previously compiled callers keep exactly the same contract. This token has
 * no per-query state. Only its identity is inspected, never a user lambda's equals.
 */
@PublishedApi
internal object ImmediateSelection : (KTableForSelect<*>, KPojo) -> Nothing {
    override fun invoke(table: KTableForSelect<*>, entity: KPojo): Nothing =
        error("An immediate selection is not a projection callback")
}

class SelectClause<Source : KPojo, Selected : KPojo, Context : KPojo>(
    pojo: Source,
    setSelectFields: ToSelect<Source, Any?> = null,
    projectionType: KType,
    nullableProjectionType: KType,
    contextPojo: Context = pojo as Context,
    sourceQuery: KSelectable<*>? = null,
    sourceAlias: String? = null
) : KSelectable<Selected>(pojo) {
    internal val context = SelectContext<Source, Selected, Context>(
        pojo, contextPojo, projectionType, snapshotSource = setSelectFields !== ImmediateSelection
    )
    override val pojo: Source get() = context.pojo
    override val selectedType: KType get() = context.projectionType
    override val nullableSelectedType: KType = nullableProjectionType
    private val planner get() = SelectPlanner(context)

    init {
        if (sourceQuery != null && sourceAlias != null) {
            with(context) {
                this.sourceQuery = sourceQuery
                sourceTableAlias = sourceAlias
                logicDeleteStrategy = null
                qualifySource(sourceAlias)
            }
        }
        if (setSelectFields != null && setSelectFields !== ImmediateSelection) captureProjection(setSelectFields)
    }

    /**
     * Projection and ordering callbacks have independent item lists but write
     * into one query's parameter namespace. Share the bound parameter merger
     * only within this clause. A fresh query or page snapshot owns a new one.
     */
    private fun bindProjectionScope(table: KTableForSelect<*>) {
        table.bindAggregateFilter = context
        table.projectionSlots = context.compiledSqlSlots
    }

    /**
     * Only explicit projections need a selection receiver and aggregate parameter binder.
     * Keep callback dispatch outside construction of ordinary whole-entity queries.
     * A nested query may allocate an alias, so capture outputs before leaving the frame.
     */
    private fun captureProjection(select: KTableForSelect<Source>.(Source) -> Any?) {
        context.withSourceScope {
            val binding = context.sourceBinding
            val table = KTableForSelect<Source>(binding)
            if (!binding.requiresRebinding && !binding.derived) table.physicalSelection = PhysicalSelection()
            bindProjectionScope(table)
            select.invoke(table, pojo)
            if (!table.hasProjection) throw EmptyFieldsException()
            val physical = table.physicalSelection
            if (physical == null || !adoptProjection(physical)) {
                context.setProjectionItems(table.projectionItems, table.fieldOverrides)
            }
        }
    }

    /** A nested getter may allocate an alias or edit a previously captured descriptor. */
    internal fun adoptProjection(physical: PhysicalSelection): Boolean {
        if (context.sourceBinding.requiresRebinding || !physical.matchesFields()) return false
        context.adoptPhysicalSelection(physical)
        return true
    }

    /**
     * Capture one FIR column in the original source frame without creating a callback receiver.
     * Resolve the live descriptor exactly once. Its getter can introduce a correlated alias,
     * so publish the physical SQL only after the same post-capture checks used by the DSL.
     * Routed tables and relations retain the ordinary partitioning and binding rules.
     */
    @PublishedApi
    internal fun captureColumn(name: String, item: SqlSelectItem.Expr) {
        context.withSourceScope {
            val binding = context.sourceBinding
            val field = compiledColumn(pojo, name)
            if (!binding.requiresRebinding && !binding.derived) {
                val physical = PhysicalSelection()
                if (physical.appendColumn(field, item)) {
                    if (!adoptProjection(physical)) context.setProjectionItems(physical.records(), null)
                    return@withSourceScope
                }
            }
            // Never replay a stateful __columns getter on the routed or non-column path.
            val expr = binding.projectionColumn(field)
            context.setProjectionItems(listOf(KTableForSelect.ProjectionItem.FieldItem(field, expr)), null)
        }
    }

    override fun toSqlQueryPlan(wrapper: KronosDataSourceWrapper?): SqlQueryPlan =
        planner.plan(wrapper.orDefault())

    /**
     * Pagination wraps the count statement in another SELECT. Preserve its prepared
     * values independently of the builder, including edits made by later callbacks.
     */
    internal override fun buildTotalCountTask(wrapper: KronosDataSourceWrapper?): KronosQueryTask {
        val dataSource = wrapper.orDefault()
        val bindings = context.snapshotBindings(forRender = true)
        val query = planner.planStatement(dataSource, bindings, totalCount = true)
        val slots = bindings.boundSlots
        val renderedSql = query.renderForCore(
            dataSource, bindings.values, bindingFields(bindings.fields), slots, parametersArePrepared = false
        )
        return KronosQueryTask(
            KronosAtomicQueryTask(
                sql = renderedSql.sql,
                paramMap = renderedSql.parameters,
                operationType = KOperationType.SELECT,
                statement = query,
                targetType = typeOf<Int>(),
                listParameterOccurrences = renderedSql.listParameterOccurrences
            )
        ).also { task ->
            task.preparedSqlSlots = slots?.preparedFor(renderedSql)
        }
    }

    internal override fun outputStableKeyCandidates(): List<List<String>> =
        context.outputStableKeyCandidates()

    fun single(): SelectClause<Source, Selected, Context> {
        take(1)
        return this
    }

    @PublishedApi
    internal override fun prepareFirstResult() {
        take(1)
    }

    /** Keep an earlier, tighter bound, including zero, when fetching a first result. */
    fun take(count: Int): SelectClause<Source, Selected, Context> {
        context.limit = context.limit.taking(count)
        return this
    }

    /** Set the SQL offset independently so either order of skip and take keeps both clauses. */
    fun skip(count: Int): SelectClause<Source, Selected, Context> {
        context.limit = context.limit.skipping(count)
        return this
    }

    /** Reuse the literal SQL page only when no earlier call has changed this query's bounds. */
    @PublishedApi
    internal fun bindLiteralLimit(page: SqlLimit, skipFirst: Boolean) = apply {
        if (context.limit == null) context.limit = page
        else page.replayLiteral(skipFirst, { skip(it) }, { take(it) })
    }

    fun db(databaseName: String): SelectClause<Source, Selected, Context> {
        if (databaseName.isNotBlank()) {
            context.databaseName = databaseName
        }
        return this
    }

    /** Apply ordering using the current query context, including selected aliases. */
    fun orderBy(someFields: ToSort<Context, Any?>): SelectClause<Source, Selected, Context> {
        return applySort(someFields, SqlOrdering.Asc)
    }

    /** Sort bare fields descending while honoring explicit asc()/desc() directions. */
    fun orderByDesc(someFields: ToSort<Context, Any?>): SelectClause<Source, Selected, Context> {
        return applySort(someFields, SqlOrdering.Desc)
    }

    /**
     * Resolve one sort callback under the query source scope, preserving field, expression,
     * and selectable items in declaration order. Bare items receive [defaultOrdering], while
     * explicit asc() and desc() pairs keep their own direction. Bind source columns and
     * expressions through the current aliases before storing them in the query context.
     */
    private fun applySort(
        someFields: ToSort<Context, Any?>,
        defaultOrdering: SqlOrdering
    ): SelectClause<Source, Selected, Context> {
        someFields ?: throw EmptyFieldsException()
        context.withSourceScope {
            val table = KTableForSort<Context>(context.sourceBinding, defaultOrdering)
            bindProjectionScope(table)
            someFields.invoke(table, context.receiverPojo)

            // A retained mutable list may change after the callback. Only the
            // unexposed one-key case can skip creating that list altogether.
            val single = table.singleSortItem
            context.orderByItems = if (single != null) listOf(bindSortItem(single))
            else bindSortItems(table.sortedItems)
        }
        return this
    }

    /** Snapshot the actual list after callback edits, including a cleared or replaced first key. */
    private fun bindSortItems(items: List<KTableForSort.SortItem>): List<SelectOrderItem> =
        when (items.size) {
            0 -> emptyList()
            1 -> listOf(bindSortItem(items[0]))
            else -> items.map { bindSortItem(it) }
        }

    /**
     * Resolve each item against the binding in effect after the sort callback.
     * A correlated expression can introduce a new alias while the callback runs.
     * Leave selectable expressions intact for the planner's shared parameter namespace.
     */
    private fun bindSortItem(item: KTableForSort.SortItem): SelectOrderItem =
        when (item) {
            is KTableForSort.SortItem.FieldItem -> SelectOrderItem.FieldItem(
                context.sourceBinding.bindField(item.field), item.ordering, item.expr
            )
            is KTableForSort.SortItem.ExpressionItem -> SelectOrderItem.ExprItem(
                context.bindExpr(item.expression.qualifySourceAliasIfPresent(context.sourceTableAlias)),
                item.ordering
            )
            is KTableForSort.SortItem.SelectableItem -> SelectOrderItem.SelectableItem(item.query, item.ordering)
        }

    /**
     * Preserve the order of a mixed grouping callback. A grouped COUNT typically has
     * just one key, which can use a singleton list without a growable mapping buffer.
     */
    fun groupBy(someFields: ToSelect<Source, Any?>): SelectClause<Source, Selected, Context> {
        someFields ?: throw EmptyFieldsException()
        context.withSourceScope {
            pojo.afterSelect(context.sourceBinding) {
                someFields(it)
                val keys = projectionItems
                val items = if (keys.size == 1) {
                    listOf(SqlGroupingItem.Expr(groupExpression(keys[0]) ?: throw EmptyFieldsException()))
                } else {
                    buildList<SqlGroupingItem.Expr>(keys.size) {
                        for (key in keys) {
                            val expression = groupExpression(key) ?: continue
                            add(SqlGroupingItem.Expr(expression))
                        }
                    }
                }
                // Validate before replacing a previous successful grouping.
                if (items.isEmpty()) throw EmptyFieldsException()
                context.grouping = SqlGroup(items = items)
            }
        }
        return this
    }

    /**
     * A nested callback can introduce a source alias. Reuse the FIR column when it
     * still names the same source, otherwise resolve the actual column after capture.
     * Scalar subqueries and stars do not contribute grouping expressions.
     */
    private fun groupExpression(key: KTableForSelect.ProjectionItem): SqlExpr? = when (key) {
        is KTableForSelect.ProjectionItem.FieldItem -> context.groupColumn(key.expr, key.field)
        is KTableForSelect.ProjectionItem.SelectItemValue -> (key.item as? SqlSelectItem.Expr)?.let {
            context.bindExpr(it.expr.qualifySourceAliasIfPresent(context.sourceTableAlias))
        }
        is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> null
    }

    fun distinct(): SelectClause<Source, Selected, Context> {
        context.distinct = true
        return this
    }

    private fun applyOffsetPage(offset: Int, pageSize: Int) {
        context.limit = pageLimit(pageSize, offset)
    }

    private fun prepareCursorPage(fetchSize: Int) {
        context.prepareCursorOrder()
        context.limit = pageLimit(fetchSize)
    }

    fun cascade(enabled: Boolean): SelectClause<Source, Selected, Context> {
        context.cascadeEnabled = enabled
        return this
    }

    fun cascade(someFields: ToReference<Source, Any?>): SelectClause<Source, Selected, Context> {
        someFields ?: throw EmptyFieldsException()
        context.cascadeEnabled = true
        context.withSourceScope {
            pojo.afterReference {
                someFields(it)
                if (fields.isEmpty()) {
                    throw EmptyFieldsException()
                }
                context.cascadeAllowed = fields.toSet()
            }
        }
        return this
    }

    fun by(someFields: ToSelect<Source, Any?>): SelectClause<Source, Selected, Context> {
        someFields ?: throw EmptyFieldsException()
        context.withSourceScope {
            pojo.afterSelect(context.sourceBinding) {
                someFields(it)
                if (fields.isEmpty()) {
                    throw EmptyFieldsException()
                }
                context.addFieldConditions(fields, context.sourceValues)
            }
        }
        return this
    }

    fun where(selectCondition: ToFilter<Source, Boolean?>? = null): SelectClause<Source, Selected, Context> {
        if (selectCondition == null) {
            context.addSourceValueConditions()
            return this
        }
        applyPredicate(selectCondition, having = false)
        return this
    }

    fun having(selectCondition: ToFilter<Source, Boolean?>? = null): SelectClause<Source, Selected, Context> {
        applyPredicate(selectCondition ?: throw EmptyFieldsException(), having = true)
        return this
    }

    /**
     * Bind WHERE and HAVING callbacks in the same source frame as their merged parameters.
     * Each callback receives fresh condition state and the original query value snapshot.
     * Invoke it directly to avoid wrapping every predicate in another capturing callback.
     */
    private fun applyPredicate(condition: ToFilter<Source, Boolean?>, having: Boolean) {
        context.withSourceScope {
            val table = KTableForCondition<Source>(context.sourceBinding)
            table.sourceValues = context.sourceValues
            table.operationType = context.operationType
            condition.invoke(table, pojo)

            // Qualification and imports must observe aliases established inside the callback.
            context.capturePredicate(table, having)
        }
    }

    fun page(pageIndex: Int, pageSize: Int): OffsetPageQuery<Selected> {
        require(pageIndex > 0) { "Page index must be greater than zero." }
        require(pageSize > 0) { "Page size must be greater than zero." }
        val offset = checkedPageOffset(pageIndex, pageSize)
        val query = paginationSnapshot()
        query.applyOffsetPage(offset, pageSize)
        return OffsetPageQuery(query, pageIndex, pageSize)
    }

    fun cursor(pageSize: Int, after: Cursor? = null): CursorPageQuery<Selected> {
        require(pageSize > 0) { "Page size must be greater than zero." }
        val fetchSize = checkedCursorFetchSize(pageSize)
        val query = paginationSnapshot()
        query.context.cursorSpec = CursorSpec(after, pageSize)
        query.prepareCursorPage(fetchSize)
        val fields = query.context.orderByItems.map { item ->
            require(item is SelectOrderItem.FieldItem) { "Cursor pagination requires field-based orderBy items." }
            val resultLabel = query.context.cursorValueLabel(item.field)
            CursorPageField(
                name = item.field.name,
                resultLabel = resultLabel,
                hidden = query.context.cursorOnlySelectFields.any { (_, label) -> label == resultLabel }
            )
        }
        return CursorPageQuery(query, pageSize, fields)
    }

    private fun paginationSnapshot(): SelectClause<Source, Selected, Context> =
        SelectClause<Source, Selected, Context>(
            pojo = pojo,
            projectionType = selectedType,
            nullableProjectionType = nullableSelectedType,
            contextPojo = context.receiverPojo
        ).also { snapshot -> snapshot.context.copyStateFrom(context) }

    fun patch(vararg pairs: Pair<String, Any?>): SelectClause<Source, Selected, Context> {
        context.sourceValues.putAll(pairs)
        context.patchValues.putAll(pairs)
        return this
    }

    fun lock(lock: SqlLock? = SqlLock.Update()): SelectClause<Source, Selected, Context> {
        context.lock = lock
        return this
    }

    /** Explicit parameters take precedence, including aliases contributed by a nested query. */
    private fun bindingFields(parameterFields: Map<String, Field>): Map<String, Field> = when {
        parameterFields.isEmpty() -> context.fieldMap
        context.fieldMap.isEmpty() -> parameterFields
        else -> BindingFields(context.fieldMap, parameterFields)
    }

    /** Ordinary selects expose their selected type to task hooks and result mappers. */
    override fun build(wrapper: KronosDataSourceWrapper?): KronosQueryTask =
        buildForResult(wrapper, context.projectionType)

    /**
     * Render the current plan and snapshot its output metadata before attaching relation loaders.
     * A constructor projection supplies its DTO type for events, while SQL column metadata
     * still comes from the individual expressions that feed the constructor.
     * A query with cascading disabled must never inspect the relation graph or build its sets.
     * The SQL and mapping metadata remain identical for both execution paths.
     */
    internal fun buildForResult(wrapper: KronosDataSourceWrapper?, resultType: KType): KronosQueryTask =
        newQueryTask(wrapper.orDefault(), resultType, null)

    /**
     * Construct one fresh task. An immediate read can supply its final logical
     * type and descriptor now, so no replacement task or repeated label checks
     * are needed. Always derive column metadata from the live selection.
     */
    private fun newQueryTask(
        dataSource: KronosDataSourceWrapper,
        resultType: KType,
        targetTypeInfo: StaticTypeInfo?
    ): KronosQueryTask {
        // Only a caller exporting a plan needs the extra container and writable slot copy.
        val bindings = context.snapshotBindings(forRender = true)
        val query = planner.planStatement(dataSource, bindings, totalCount = false)
        // Resolve the live dialect and apply codecs in the same renderer used by the public API.
        val rendered = query.renderForCore(
            dataSource, bindings.values, bindingFields(bindings.fields), bindings.boundSlots, parametersArePrepared = false
        )
        val root = resultTask(query, rendered, resultType, targetTypeInfo)
        // Keep the normal task wrapper and event hooks even without a relation loader.
        return if (context.cascadeEnabled) attachCascade(root) else root.toKronosQueryTask()
    }

    /**
     * Capture mapping metadata only after the renderer and its codecs have run.
     * Keep task construction independent of query planning so the two routines
     * can warm up separately. Every invocation still gets its own task and stash.
     */
    private fun resultTask(
        query: SqlQuery.Select,
        rendered: RenderedSql,
        resultType: KType,
        targetTypeInfo: StaticTypeInfo?
    ): KronosAtomicQueryTask =
        KronosAtomicQueryTask(
            sql = rendered.sql,
            paramMap = rendered.parameters,
            operationType = KOperationType.SELECT,
            statement = query,
            targetType = resultType,
            targetTypeInfo = targetTypeInfo,
            resultColumns = taskColumns(),
            listParameterOccurrences = rendered.listParameterOccurrences
        )

    /** A scalar can hand its label and live field to the mapper without a temporary index. */
    private fun taskColumns() = if (context.selectAll) {
        resultColumns(emptyMap(), context.defaultSelectColumns, null)
    } else {
        val scalar = context.scalarOutput
        resultColumns(if (scalar == null) context.selectedFieldsByOutputName else emptyMap(), emptyList(), scalar)
    }

    /** Only cascade-enabled reads inspect allowed fields, relations and the selected property set. */
    private fun attachCascade(root: KronosAtomicQueryTask): KronosQueryTask =
        CascadeSelectClause.buildForSelection(
            context.cascadeAllowed,
            pojo,
            root,
            if (context.selectAll) context.defaultSelectFields else context.selectedFields,
            context.cascadeFields,
            context.operationType,
            context.cascadeSelectedProps.orEmpty()
        )

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapListInContext")
    fun toMapList(): List<Map<String, Any?>> = toMapList(wrapper)

    fun toMapList(wrapper: KronosDataSourceWrapper? = null): List<Map<String, Any?>> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toMapList(dataSource)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> toList(targetTypeInfo: StaticTypeInfo? = null): List<T> =
        toList<T>(wrapper, targetTypeInfo)

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER", "UNCHECKED_CAST")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> toList(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<T> = listAs(wrapper, typeOf<T>(), targetTypeInfo) as List<T>

    /** Only the immediate, non-cascading call owns a task that cannot be reused by its caller. */
    @PublishedApi
    @JvmSynthetic
    internal fun listAs(
        wrapper: KronosDataSourceWrapper?,
        type: KType,
        info: StaticTypeInfo?
    ): List<Any?> {
        val dataSource = wrapper.orDefault()
        if (context.cascadeEnabled) return build(dataSource).toList(dataSource, type, QueryType.ToList, info)
        val task = newQueryTask(dataSource, type, info)
        return task.executeList(dataSource, QueryType.ToList, task.atomicTask)
    }

    /** The first-row limit and tenant have already been resolved by KSelectable. */
    @JvmSynthetic
    internal override fun firstResult(
        dataSource: KronosDataSourceWrapper,
        targetType: KType,
        required: Boolean,
        targetTypeInfo: StaticTypeInfo?
    ): Any? {
        if (context.cascadeEnabled) return super.firstResult(dataSource, targetType, required, targetTypeInfo)
        val task = newQueryTask(dataSource, targetType, targetTypeInfo)
        return task.executeFirst(dataSource, QueryType.First, required, task.atomicTask)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun toList(): List<Selected> = toList(wrapper)

    @JvmName("toProjectionList")
    @Suppress("UNCHECKED_CAST")
    fun toList(wrapper: KronosDataSourceWrapper? = null): List<Selected> =
        listAs(wrapper, selectedType, null) as List<Selected>

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapInContext")
    fun toMap(): Map<String, Any?> = toMap(wrapper)

    fun toMap(wrapper: KronosDataSourceWrapper? = null): Map<String, Any?> {
        take(1)
        val dataSource = wrapper.orDefault()
        return build(dataSource).toMap(dataSource)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapOrNullInContext")
    fun toMapOrNull(): Map<String, Any?>? = toMapOrNull(wrapper)

    fun toMapOrNull(wrapper: KronosDataSourceWrapper? = null): Map<String, Any?>? {
        take(1)
        val dataSource = wrapper.orDefault()
        return build(dataSource).toMapOrNull(dataSource)
    }

}

/**
 * A range predicate can bind two parameters against a model with dozens of aliases.
 * Resolve each spelling against both maps before fieldForParameter tries the next
 * suffix. The renderer only calls get, so it never needs to copy the alias table.
 */
private class BindingFields(
    private val source: Map<String, Field>,
    private val parameters: Map<String, Field>
) : AbstractMap<String, Field>() {
    override fun get(key: String): Field? = parameters[key] ?: source[key]
    override val entries get() = (source + parameters).entries
}
