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

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.ProjectionResultColumns
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.cache.DefaultSelectColumns
import com.kotlinorm.cache.kPojoAllFieldsCache
import com.kotlinorm.enums.QueryType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.orm.insert.InsertClause
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToInsertSelect
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.createKPojo
import com.kotlinorm.utils.isDynamicKPojoMarker
import com.kotlinorm.wrappers.fixedResultColumns
import kotlin.jvm.JvmName
import kotlin.jvm.JvmSynthetic
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Resolve the connector once per terminal operation. SQL planning, rendering, execution
 * and cascade loading must see the same tenant. Never remember a route on the query
 * itself, since the next invocation can run under a different request.
 */
abstract class KSelectable<Selected : KPojo>(
    internal open val pojo: KPojo
) {
    @PublishedApi
    internal abstract val selectedType: KType

    @PublishedApi
    internal open val nullableSelectedType: KType
        get() = selectedType

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosQueryTask = build(wrapper)

    abstract fun build(wrapper: KronosDataSourceWrapper? = null): KronosQueryTask

    @PublishedApi
    internal abstract fun toSqlQueryPlan(wrapper: KronosDataSourceWrapper? = null): SqlQueryPlan

    @PublishedApi
    internal open fun prepareFirstResult() = Unit

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun <R> toList(mapper: (KronosRow) -> R): List<R> = toList<R>(wrapper, mapper)

    /** Maps each result row directly through a wrapper-provided [KronosRow] cursor. */
    fun <R> toList(
        wrapper: KronosDataSourceWrapper? = null,
        mapper: (KronosRow) -> R
    ): List<R> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList(dataSource, mapper)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> first(targetTypeInfo: StaticTypeInfo? = null): T = first<T>(wrapper, targetTypeInfo)

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> first(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): T = firstAs(wrapper, typeOf<T>(), targetTypeInfo) as T

    /**
     * Keep only the reified type and cast at each typed call site. The shared
     * terminal applies the first-row limit, resolves one tenant for planning and
     * execution, then uses the requested type's nullability for an empty result.
     */
    @PublishedApi
    @JvmSynthetic
    internal fun firstAs(
        wrapper: KronosDataSourceWrapper?,
        targetType: KType,
        targetTypeInfo: StaticTypeInfo?
    ): Any? {
        prepareFirstResult()
        val dataSource = wrapper.orDefault()
        return firstResult(dataSource, targetType, !targetType.isMarkedNullable, targetTypeInfo)
    }

    /** Preserve custom build hooks unless the selectable owns the complete execution task. */
    @JvmSynthetic
    internal open fun firstResult(
        dataSource: KronosDataSourceWrapper,
        targetType: KType,
        required: Boolean,
        targetTypeInfo: StaticTypeInfo?
    ): Any? = build(dataSource).first(dataSource, targetType, QueryType.First, required, targetTypeInfo)

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    fun first(): Selected = first(wrapper)

    @JvmName("firstProjection")
    @Suppress("UNCHECKED_CAST")
    fun first(wrapper: KronosDataSourceWrapper? = null): Selected {
        prepareFirstResult()
        val dataSource = wrapper.orDefault()
        val type = selectedType
        return firstResult(dataSource, type, !type.isMarkedNullable, null) as Selected
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    fun <R> first(mapper: (KronosRow) -> R): R = first<R>(wrapper, mapper)

    /** Maps the first result row directly through a wrapper-provided [KronosRow] cursor. */
    fun <R> first(
        wrapper: KronosDataSourceWrapper? = null,
        mapper: (KronosRow) -> R
    ): R {
        prepareFirstResult()
        val dataSource = wrapper.orDefault()
        return build(dataSource).first(dataSource, mapper)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstOrNullInContext")
    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> firstOrNull(targetTypeInfo: StaticTypeInfo? = null): T? =
        firstOrNull<T>(wrapper, targetTypeInfo)

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> firstOrNull(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): T? = firstAs(wrapper, typeOf<T?>(), targetTypeInfo) as T?

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstOrNullInContext")
    fun firstOrNull(): Selected? = firstOrNull(wrapper)

    @JvmName("firstProjectionOrNull")
    @Suppress("UNCHECKED_CAST")
    fun firstOrNull(wrapper: KronosDataSourceWrapper? = null): Selected? {
        prepareFirstResult()
        val dataSource = wrapper.orDefault()
        return firstResult(dataSource, nullableSelectedType, false, null) as Selected?
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstOrNullInContext")
    fun <R> firstOrNull(mapper: (KronosRow) -> R): R? = firstOrNull<R>(wrapper, mapper)

    /** Maps the first result row directly through a wrapper-provided [KronosRow] cursor. */
    fun <R> firstOrNull(
        wrapper: KronosDataSourceWrapper? = null,
        mapper: (KronosRow) -> R
    ): R? {
        prepareFirstResult()
        val dataSource = wrapper.orDefault()
        return build(dataSource).firstOrNull(dataSource, mapper)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toSqlQueryInContext")
    fun toSqlQuery(): SqlQuery = toSqlQuery(wrapper)

    open fun toSqlQuery(wrapper: KronosDataSourceWrapper? = null): SqlQuery = toSqlQueryPlan(wrapper).query

    internal open fun buildTotalCountTask(wrapper: KronosDataSourceWrapper? = null): KronosQueryTask =
        error("Total count is not supported for ${this::class.simpleName}.")

    internal open fun outputStableKeyCandidates(): List<List<String>> = emptyList()

    /**
     * Collect target types and source storage policies directly into the task's result map.
     * Generated scalar and expression labels come from the selected type. Physical fields
     * take precedence for aliases, but a missing source KType must not erase a typed result.
     * A closed [scalar] supplies the same label and descriptor as a one-entry index.
     * Only a wider target or a mismatched label needs that index for the full merge.
     */
    @OptIn(InternalKronosApi::class)
    internal fun resultColumns(
        fieldsByLabel: Map<String, Field> = emptyMap(),
        defaultColumns: List<Field> = emptyList(),
        scalar: PhysicalSelection? = null
    ): Map<String, ResultColumnMetadata> {
        val type = selectedType
        val target = if (type.isDynamicKPojoMarker()) null else kPojoAllFieldsCache[type]
        if (target == null && defaultColumns.isEmpty()) {
            // A constructor has no target declarations to reconcile. Keep the
            // generated scalar capture intact until it actually needs a map.
            if (fieldsByLabel.size <= 2) {
                if (scalar != null) return scalarColumns(checkNotNull(scalar.singleField), scalar.singleLabel)
                return projectionResultColumns(fieldsByLabel)
            }
            // Preserve reads from caller-owned default lists even when currently empty.
            if (defaultColumns === emptyList<Field>()) return wideProjectionColumns(scalar?.fields ?: fieldsByLabel)
        }
        return entityResultColumns(target, defaultColumns, fieldsByLabel, scalar)
    }

    /** Resolve generated aliases and implicit columns only for queries with a target or defaults. */
    @OptIn(InternalKronosApi::class)
    private fun entityResultColumns(
        target: Set<Field>?,
        defaultColumns: List<Field>,
        fieldsByLabel: Map<String, Field>,
        scalar: PhysicalSelection?
    ): Map<String, ResultColumnMetadata> {
        if (defaultColumns is DefaultSelectColumns && fieldsByLabel.isEmpty() && target != null) {
            defaultColumns.resultColumns(target)?.let { return it }
        }
        // A single generated label cannot collide with itself. Resolve its final field
        // before allocating descriptors, but keep custom getters on the ordinary path.
        if (defaultColumns.isEmpty() && target?.size == 1 && fieldsByLabel.size <= 1) {
            singleResultColumn(target.first(), fieldsByLabel, scalar)?.let { return it }
        }
        return mergeResultColumns(target, defaultColumns, scalar?.fields ?: fieldsByLabel)
    }

    /** A lone typed argument needs its captured label and live conversion policy only. */
    @OptIn(InternalKronosApi::class)
    private fun scalarColumns(field: Field, label: String): Map<String, ResultColumnMetadata> {
        val first = field.resultDescriptor(label) ?: return emptyMap()
        return ProjectionResultColumns(first, null)
    }

    /**
     * The source map already has one entry per output label. An empty target
     * means there is no previous metadata to inspect or override. Preserve the
     * encounter order and omit untyped expressions exactly as the merge does.
     */
    @OptIn(InternalKronosApi::class)
    private fun wideProjectionColumns(fields: Map<String, Field>): Map<String, ResultColumnMetadata> =
        fixedResultColumns {
            for ((label, field) in fields) {
                val descriptor = field.resultDescriptor(label) ?: continue
                put(label, descriptor)
            }
        }

    /**
     * Only explicit field arguments provide metadata for a constructor. Preserve
     * the encounter order, omitting untyped fields just as the full merge does.
     * A computed argument like COUNT has no source descriptor.
     */
    @OptIn(InternalKronosApi::class)
    private fun projectionResultColumns(fields: Map<String, Field>): Map<String, ResultColumnMetadata> {
        if (fields.isEmpty()) return emptyMap()
        if (fields is ProjectionFieldPair) return fields.pairResultColumns()
        var first: ResultColumnMetadata? = null
        for ((label, field) in fields) {
            val column = field.resultDescriptor(label) ?: continue
            if (first != null) return ProjectionResultColumns(first, column)
            first = column
        }
        return if (first == null) emptyMap() else ProjectionResultColumns(first, null)
    }

    /** Resolve both fields in order without materializing the pair's map entries. */
    @OptIn(InternalKronosApi::class)
    private fun ProjectionFieldPair.pairResultColumns(): Map<String, ResultColumnMetadata> {
        val first = firstField.resultDescriptor(firstLabel)
        val second = secondField.resultDescriptor(secondLabel)
        return when {
            first != null -> ProjectionResultColumns(first, second)
            second != null -> ProjectionResultColumns(second, null)
            else -> emptyMap()
        }
    }

    /** A computed expression without a declared field type has no physical descriptor. */
    @OptIn(InternalKronosApi::class)
    private fun Field.resultDescriptor(label: String): ResultColumnMetadata? =
        kType?.let { ResultColumnMetadata(it, this, columnLabel = label) }

    /**
     * Merge potentially overlapping declarations only when a cached or single descriptor
     * cannot represent the result. The first declaration establishes order, and a typed
     * source field supplies the final conversion policy without moving the label.
     */
    @OptIn(InternalKronosApi::class)
    private fun mergeResultColumns(
        target: Iterable<Field>?,
        defaultColumns: List<Field>,
        fieldsByLabel: Map<String, Field>
    ): Map<String, ResultColumnMetadata> =
        fixedResultColumns {
            target?.forEach { field ->
                val label = field.name.ifBlank { field.columnName }
                putResultColumn(label, field)
            }
            // Resolve duplicate dynamic labels before examining the final declaration's type.
            if (defaultColumns.any { it.kType == null }) {
                defaultColumns.associateBy { it.name }.forEach { (label, field) -> putResultColumn(label, field) }
            } else {
                defaultColumns.forEach { field -> putResultColumn(field.name, field) }
            }
            fieldsByLabel.forEach { (label, field) -> putResultColumn(label, field) }
        }

    /**
     * For a one-column projection the source may replace the generated field's
     * storage and date policies. Without a source type the generated descriptor
     * wins. Return null to run the full merge for a second label or any subclass
     * whose accessors could make the intermediate descriptor observable.
     */
    @OptIn(InternalKronosApi::class)
    private fun singleResultColumn(
        target: Field,
        fieldsByLabel: Map<String, Field>,
        scalar: PhysicalSelection?
    ): Map<String, ResultColumnMetadata>? {
        if (target::class != Field::class) return null
        val label = target.name.ifBlank { target.columnName }
        val field = if (scalar == null && fieldsByLabel.isEmpty()) target else {
            val source = singleSourceField(label, fieldsByLabel, scalar) ?: return null
            if (source::class != Field::class) return null
            if (source.kType != null) source else target
        }
        // The label is captured here, so a cursor can safely bind it once.
        return scalarColumns(field, label)
    }

    /** Differently cased labels still need the normal ambiguity check in the full merge. */
    private fun singleSourceField(
        label: String, fieldsByLabel: Map<String, Field>, scalar: PhysicalSelection?
    ): Field? = when {
        scalar == null -> fieldsByLabel[label]
        scalar.singleLabel == label -> checkNotNull(scalar.singleField)
        else -> null
    }

    /** Most default fields already came from the same cached column instance. */
    @OptIn(InternalKronosApi::class)
    private fun MutableMap<String, ResultColumnMetadata>.putResultColumn(label: String, field: Field) {
        val type = field.kType ?: return
        if (get(label)?.field !== field) put(label, ResultColumnMetadata(type, field, columnLabel = label))
    }

    @Suppress("UNUSED")
    fun alias(@Suppress("UNUSED_PARAMETER") alias: String): KSelectable<Selected> = this

    /**
     * Builds an INSERT SELECT clause using this query's Selected row type as the value-mapping receiver.
     */
    inline fun <reified Target : KPojo> insertInto(
        noinline values: ToInsertSelect<Selected, Any?> = null
    ): InsertClause<Target> = insert<Target>(values)

    inline fun <reified Target : KPojo> insert(
        noinline values: ToInsertSelect<Selected, Any?> = null
    ): InsertClause<Target> {
        return InsertClause(createKPojo<Target>()).fromSource(this, values)
    }
}
