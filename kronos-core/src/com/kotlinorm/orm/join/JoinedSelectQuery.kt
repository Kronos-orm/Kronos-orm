/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.join

import kotlin.jvm.JvmName

import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.dsl.KTableForSort.Companion.afterSort
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.KronosQueryTask.Companion.toKronosQueryTask
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.functions.KronosFunctionExpressions.withQualifiedFieldArgs
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeJoinClause
import com.kotlinorm.orm.pagination.Cursor
import com.kotlinorm.orm.pagination.CursorPageField
import com.kotlinorm.orm.pagination.CursorPageQuery
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.pagination.OffsetPageQuery
import com.kotlinorm.orm.pagination.checkedCursorFetchSize
import com.kotlinorm.orm.pagination.checkedPageOffset
import com.kotlinorm.orm.select.replayLiteral
import com.kotlinorm.orm.select.skipping
import com.kotlinorm.orm.select.taking
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.orm.sql.toSqlParameterEq
import com.kotlinorm.orm.select.pageLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.toLinkedSet
import kotlin.reflect.KType
import kotlin.reflect.typeOf

class JoinedSelectQuery<Source : KPojo, Selected : KPojo, Context : KPojo> @PublishedApi internal constructor(
    @PublishedApi internal val state: JoinSourceState<Source>,
    projectionType: KType,
    nullableProjectionType: KType,
    contextPojo: Context,
    fields: ToSelect<Source, Any?> = null
) : KSelectable<Selected>(state.root), JoinResult {
    override val pojo: Source = state.root
    override val selectedType: KType = projectionType
    override val nullableSelectedType: KType = nullableProjectionType
    internal val context = JoinedSelectContext<Source, Selected, Context>(
        state,
        contextPojo,
        projectionType,
        nullableProjectionType,
        implicitProjection = fields == null
    )
    private val planner = JoinedSelectPlanner(context)

    init {
        if (fields != null) {
            context.withSourceScope {
                pojo.afterSelect {
                    bindAggregateFilter = context::mergeParameters
                    projectionSlots = context.compiledSqlSlots
                    withQualifiedFieldArgs { fields.invoke(this@afterSelect, pojo) }
                    if (!hasProjection) throw EmptyFieldsException()
                    // registerProjectionItems allocates unique names into a fresh list.
                    context.registerProjectionItems(projectionItems, fieldOverrides)
                }
            }
        }
    }

    override fun toSqlQueryPlan(wrapper: KronosDataSourceWrapper?): SqlQueryPlan =
        planner.plan(wrapper.orDefault())

    /**
     * Reuse normal JOIN field precedence for count parameters. Only the count
     * projection changes, and its task never requires a relation loader.
     */
    internal override fun buildTotalCountTask(wrapper: KronosDataSourceWrapper?): KronosQueryTask {
        val dataSource = wrapper.orDefault()
        val plan = planner.planTotalCount(dataSource)
        val rendered = renderStatement(
            dataSource,
            plan.query,
            plan.parameters,
            context.bindingFields(plan.parameterFields),
            plan.compiledSqlSlots
        )
        return KronosQueryTask(
            KronosAtomicQueryTask(
                sql = rendered.sql,
                paramMap = rendered.parameters,
                operationType = KOperationType.SELECT,
                statement = plan.query,
                targetType = typeOf<Int>(),
                listParameterOccurrences = rendered.listParameterOccurrences
            )
        ).also { task ->
            task.preparedSqlSlots = plan.compiledSqlSlots?.preparedFor(rendered)
        }
    }

    fun single(): JoinedSelectQuery<Source, Selected, Context> = take(1)

    @PublishedApi
    internal override fun prepareFirstResult() {
        take(1)
    }

    /** Keep an earlier, tighter bound, including zero, when fetching a first result. */
    fun take(count: Int): JoinedSelectQuery<Source, Selected, Context> {
        context.limit = context.limit.taking(count)
        return this
    }

    /** Set the SQL offset independently so either order of skip and take keeps both clauses. */
    fun skip(count: Int): JoinedSelectQuery<Source, Selected, Context> {
        context.limit = context.limit.skipping(count)
        return this
    }

    /** Reuse the literal SQL page only when no earlier call has changed this query's bounds. */
    @PublishedApi
    internal fun bindLiteralLimit(page: SqlLimit, skipFirst: Boolean) = apply {
        if (context.limit == null) context.limit = page
        else page.replayLiteral(skipFirst, { skip(it) }, { take(it) })
    }

    fun db(vararg databaseOfSources: Pair<KPojo, String>): JoinedSelectQuery<Source, Selected, Context> {
        databaseOfSources.forEach { (source, database) -> context.setDatabase(source, database) }
        return this
    }

    /** Apply ordering using the joined projection context. */
    fun orderBy(fields: ToSort<Context, Any?>): JoinedSelectQuery<Source, Selected, Context> {
        return applySort(fields, SqlOrdering.Asc)
    }

    /** Sort bare joined fields descending while honoring explicit asc()/desc() directions. */
    fun orderByDesc(fields: ToSort<Context, Any?>): JoinedSelectQuery<Source, Selected, Context> {
        return applySort(fields, SqlOrdering.Desc)
    }

    /**
     * Evaluate each sort callback in the joined source scope. The current call supplies
     * the direction for bare fields, so reusing a callback across orderBy and orderByDesc
     * preserves both explicit directions and the selected table qualifiers.
     */
    private fun applySort(
        fields: ToSort<Context, Any?>,
        defaultOrdering: SqlOrdering
    ): JoinedSelectQuery<Source, Selected, Context> {
        fields ?: throw EmptyFieldsException()
        context.withSourceScope {
            context.receiverPojo.afterSort(defaultOrdering) {
                bindAggregateFilter = context::mergeParameters
                projectionSlots = context.compiledSqlSlots
                withQualifiedFieldArgs { fields.invoke(this@afterSort, context.receiverPojo) }
                // A callback may retain its receiver. Keep its later edits out of this query.
                context.orderByItems = sortedItems.toList()
            }
        }
        return this
    }

    fun groupBy(fields: ToSelect<Source, Any?>): JoinedSelectQuery<Source, Selected, Context> {
        fields ?: throw EmptyFieldsException()
        context.withSourceScope {
            pojo.afterSelect {
                withQualifiedFieldArgs { fields.invoke(this@afterSelect, pojo) }
                if (this.fields.isEmpty()) throw EmptyFieldsException()
                context.groupByFields = this.fields.toLinkedSet()
            }
        }
        return this
    }

    fun distinct(): JoinedSelectQuery<Source, Selected, Context> {
        context.distinct = true
        return this
    }

    private fun applyOffsetPage(offset: Int, pageSize: Int) {
        context.limit = pageLimit(pageSize, offset)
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
        query.context.prepareCursorOrder()
        query.context.limit = pageLimit(fetchSize)
        val fields = query.context.orderByItems.map { item ->
            require(item is KTableForSort.SortItem.FieldItem) {
                "Cursor pagination requires field-based orderBy items."
            }
            val resultLabel = query.context.cursorValueLabel(item.field)
            CursorPageField(
                name = item.field.name,
                key = query.context.cursorKey(item.field),
                resultLabel = resultLabel,
                hidden = query.context.cursorOnlySelectFields.any { (_, label) -> label == resultLabel }
            )
        }
        return CursorPageQuery(query, pageSize, fields)
    }

    private fun paginationSnapshot(): JoinedSelectQuery<Source, Selected, Context> =
        JoinedSelectQuery<Source, Selected, Context>(
            state = state,
            projectionType = selectedType,
            nullableProjectionType = nullableSelectedType,
            contextPojo = context.receiverPojo
        ).also { snapshot -> snapshot.context.copyStateFrom(context) }

    fun cascade(enabled: Boolean): JoinedSelectQuery<Source, Selected, Context> {
        context.cascadeEnabled = enabled
        return this
    }

    fun cascade(fields: ToReference<Source, Any?>): JoinedSelectQuery<Source, Selected, Context> {
        fields ?: throw EmptyFieldsException()
        context.cascadeEnabled = true
        context.withSourceScope {
            pojo.afterReference {
                fields.invoke(this@afterReference, pojo)
                if (this.fields.isEmpty()) throw EmptyFieldsException()
                context.cascadeAllowed = this.fields.toSet()
            }
        }
        return this
    }

    fun by(fields: ToSelect<Source, Any?>): JoinedSelectQuery<Source, Selected, Context> {
        fields ?: throw EmptyFieldsException()
        context.withSourceScope {
            pojo.afterSelect {
                fields.invoke(this@afterSelect, pojo)
                if (this.fields.isEmpty()) throw EmptyFieldsException()
                val expressions = this.fields.map { field ->
                    val parameterName = context.bindParameter(field.name, context.sourceValue(field), field)
                    field.toSqlParameterEq(parameterName, useTableAlias = true)
                }
                context.andWhere(context.andAll(expressions))
            }
        }
        return this
    }

    fun where(condition: ToFilter<Source, Boolean?>? = null): JoinedSelectQuery<Source, Selected, Context> {
        if (condition == null) return this
        applyCondition(condition, forHaving = false)
        return this
    }

    fun having(condition: ToFilter<Source, Boolean?>? = null): JoinedSelectQuery<Source, Selected, Context> {
        applyCondition(condition ?: throw EmptyFieldsException(), forHaving = true)
        return this
    }

    /**
     * Give each predicate its own receiver and capture its parameters before leaving
     * the frame. WHERE and HAVING read the same source values, but each appends its
     * expression to a different clause and keeps its own slot identities.
     */
    private fun applyCondition(condition: ToFilter<Source, Boolean?>, forHaving: Boolean) {
        context.withSourceScope {
            val receiver = KTableForCondition<Source>()
            receiver.sourceValues = context.sourceValues
            receiver.operationType = context.operationType
            withQualifiedFieldArgs { condition.invoke(receiver, pojo) }
            val expression = receiver.sqlExpr ?: return@withSourceScope
            val values = receiver.capturedValues
            val fields = receiver.capturedFields
            if (forHaving) context.andHaving(expression, values, fields, receiver.compiledSqlSlots)
            else context.andWhere(expression, values, fields, receiver.compiledSqlSlots)
        }
    }

    fun patch(vararg pairs: Pair<String, Any?>): JoinedSelectQuery<Source, Selected, Context> {
        context.sourceValues.putAll(pairs)
        context.patchValues.putAll(pairs)
        return this
    }

    fun lock(lock: SqlLock? = SqlLock.Update()): JoinedSelectQuery<Source, Selected, Context> {
        context.lock = lock
        return this
    }

    /** Expose the regular joined projection type to hooks unless a DTO mapper owns the result. */
    override fun build(wrapper: KronosDataSourceWrapper?): KronosQueryTask =
        buildForResult(wrapper, selectedType)

    /**
     * Render and snapshot the projection before deciding whether to attach cascade
     * loaders. Plain joins still get all column descriptors and normal task hooks,
     * without creating a mutable field copy and a source list just to discard them.
     */
    internal fun buildForResult(wrapper: KronosDataSourceWrapper?, resultType: KType): KronosQueryTask {
        val dataSource = wrapper.orDefault()
        val plan = toSqlQueryPlan(dataSource)
        val rendered = renderStatement(
            dataSource,
            plan.query,
            plan.parameters,
            context.bindingFields(plan.parameterFields),
            plan.compiledSqlSlots
        )
        val resultFieldsByLabel = if (context.selectAll) {
            context.defaultSelectFields.associateBy { it.name }
        } else {
            context.selectedFieldsByOutputName
        }
        val root = KronosAtomicQueryTask(
            sql = rendered.sql,
            paramMap = rendered.parameters,
            operationType = KOperationType.SELECT,
            statement = plan.query,
            targetType = resultType,
            resultColumns = resultColumns(resultFieldsByLabel),
            listParameterOccurrences = rendered.listParameterOccurrences
        )
        // The returned wrapper is the same one used by CascadeJoinClause when disabled.
        if (!context.cascadeEnabled) return root.toKronosQueryTask()
        return CascadeJoinClause.build(
            true,
            context.cascadeAllowed,
            context.cascadeSources(),
            root,
            context.operationType,
            resultFieldsByLabel.toMutableMap(),
            context.cascadeSelectedProps ?: emptySet()
        )
    }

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

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> toList(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<T> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList<T>(dataSource, targetTypeInfo)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun toList(): List<Selected> = toList(wrapper)

    @JvmName("toProjectionList")
    @Suppress("UNCHECKED_CAST")
    fun toList(wrapper: KronosDataSourceWrapper? = null): List<Selected> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList(dataSource, selectedType) as List<Selected>
    }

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
