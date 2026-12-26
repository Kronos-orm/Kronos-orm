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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.beans.task

import com.kotlinorm.enums.QueryType
import com.kotlinorm.enums.QueryType.First
import com.kotlinorm.enums.QueryType.ToList
import com.kotlinorm.enums.QueryType.ToMap
import com.kotlinorm.enums.QueryType.ToMapList
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.requireKronosRowMapping
import com.kotlinorm.types.QueryTaskEventList
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.logAndReturn
import kotlin.jvm.JvmName
import kotlin.jvm.JvmSynthetic
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Executable facade around one [KronosAtomicQueryTask].
 *
 * Each typed terminal on a reusable task copies it with the requested logical [KType], invokes
 * hooks and global query events in a deterministic order, and delegates execution to one
 * [KronosDataSourceWrapper]. Result decoding is performed by the wrapper from that complete type
 * and the task's result-column metadata.
 *
 * @property atomicTask planned SQL, parameters, target type, and result metadata
 */
class KronosQueryTask(val atomicTask: KronosAtomicQueryTask) {
    /** Hook invoked immediately before global before-query events. Its return value is ignored. */
    var beforeQuery: (KronosQueryTask.() -> Any?)? = null

    /** Hook invoked after global after-query events with the decoded result. Its return value is ignored. */
    var afterQuery: (Any?.(QueryType, KronosDataSourceWrapper) -> Any?)? = null

    /** Set by query features whose post-processing requires materialized KPojo results. */
    internal var supportsKronosRowMapping: Boolean = true

    /** Prepared parameter slots required only when an internal feature re-renders [atomicTask.statement]. */
    internal var preparedSqlSlots: SqlSlotBindings? = null

    /**
     * Replaces the operation-local before-query hook.
     *
     * @return this task for fluent configuration
     */
    fun doBeforeQuery(beforeQuery: KronosQueryTask.() -> Any?): KronosQueryTask {
        this.beforeQuery = beforeQuery
        return this
    }

    /**
     * Replaces the operation-local after-query hook.
     *
     * @return this task for fluent configuration
     */
    fun doAfterQuery(afterQuery: (Any?.(QueryType, KronosDataSourceWrapper) -> Any?)): KronosQueryTask {
        this.afterQuery = afterQuery
        return this
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeQueryInContext")
    inline fun <T> executeQuery(
        queryType: QueryType,
        task: KronosAtomicQueryTask = atomicTask,
        crossinline queryAction: (KronosDataSourceWrapper, KronosAtomicQueryTask) -> T
    ): T = executeQuery<T>(wrapper, queryType, task, queryAction)

    /**
     * Executes [queryAction] with the explicit wrapper or Kronos default wrapper.
     *
     * Hook order is local-before, global-before, execution/logging, global-after, local-after.
     * Exceptions propagate immediately and therefore skip the remaining later stages.
     *
     * @param wrapper wrapper to use, or `null` to resolve the configured default
     * @param queryType terminal operation classification passed to logging and hooks
     * @param task atomic task passed to events and execution
     * @param queryAction wrapper-specific execution operation
     * @return the exact result returned by [queryAction]
     */
    inline fun <T> executeQuery(
        wrapper: KronosDataSourceWrapper?,
        queryType: QueryType,
        task: KronosAtomicQueryTask = atomicTask,
        crossinline queryAction: (KronosDataSourceWrapper, KronosAtomicQueryTask) -> T
    ): T {
        val dataSource = wrapper.orDefault()
        beforeQuery?.invoke(this)
        notifyQueryEvents(QueryEvent.beforeQueryEvents, task, dataSource)

        val result = task.logAndReturn(queryAction(dataSource, task), queryType)

        notifyQueryEvents(QueryEvent.afterQueryEvents, task, dataSource)
        afterQuery?.invoke(result, queryType, dataSource)
        return result
    }

    /**
     * Share iteration code across inlined terminals. Empty registries need no
     * iterator. The caller reads each registry at its original execution point
     * so a newly installed after hook can observe the current result.
     */
    @PublishedApi
    @JvmSynthetic
    internal fun notifyQueryEvents(
        events: QueryTaskEventList,
        task: KronosAtomicQueryTask,
        dataSource: KronosDataSourceWrapper
    ) {
        if (events.isNotEmpty()) events.forEach { it(task, dataSource) }
    }

    /**
     * A wrapper or query hook may rewrite the execution SQL. Keep that text
     * isolated even for an identical target, and share the planned columns and
     * stash. A supplied descriptor always takes precedence over the plan.
     */
    private fun taskForResult(type: KType, info: StaticTypeInfo?): KronosAtomicQueryTask =
        atomicTask.copy(
            targetType = type,
            targetTypeInfo = info ?: atomicTask.targetTypeInfo?.takeIf { atomicTask.targetType == type }
        )

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun toList(
        targetType: KType,
        queryType: QueryType = ToList,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<Any?> = toList(wrapper, targetType, queryType, targetTypeInfo)

    /**
     * Executes the query and decodes every row as [targetType].
     *
     * @param wrapper wrapper to use, or `null` to resolve the configured default
     * @param targetType complete row type, including generic arguments and nullability
     * @param targetTypeInfo compiler-generated static metadata for [targetType], when available
     * @param queryType terminal operation classification used by hooks and logging
     * @return decoded rows in result-set order
     */
    fun toList(
        wrapper: KronosDataSourceWrapper?,
        targetType: KType,
        queryType: QueryType = ToList,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<Any?> = executeList(wrapper, queryType, taskForResult(targetType, targetTypeInfo))

    /**
     * Callers must supply a private execution task. A reusable plan always makes
     * a copy. A direct select has already allocated its only task with the final
     * type. Both paths go through the same hooks, logging and wrapper.
     */
    @JvmSynthetic
    internal fun executeList(
        wrapper: KronosDataSourceWrapper?,
        queryType: QueryType,
        task: KronosAtomicQueryTask
    ): List<Any?> = executeQuery(wrapper, queryType, task) { dataSource, queryTask ->
        dataSource.toList(queryTask)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun <T> toList(mapper: (KronosRow) -> T): List<T> = toList<T>(wrapper, mapper)

    /**
     * Executes the query and maps each active database row without materializing the selected type first.
     *
     * The wrapper must implement [com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper].
     */
    fun <T> toList(
        wrapper: KronosDataSourceWrapper? = null,
        mapper: (KronosRow) -> T
    ): List<T> {
        requireKronosRowMapping()
        return executeQuery(wrapper, ToList) { dataSource, queryTask ->
            dataSource.requireKronosRowMapping().toList(queryTask, mapper)
        }
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    fun first(
        targetType: KType,
        queryType: QueryType = First,
        required: Boolean = !targetType.isMarkedNullable,
        targetTypeInfo: StaticTypeInfo? = null
    ): Any? = first(wrapper, targetType, queryType, required, targetTypeInfo)

    /**
     * Executes the query and decodes the first row as [targetType].
     *
     * @param wrapper wrapper to use, or `null` to resolve the configured default
     * @param targetType complete logical result type
     * @param targetTypeInfo compiler-generated static metadata for [targetType], when available
     * @param queryType terminal operation classification used by hooks and logging
     * @param required whether an empty result must throw; defaults from target nullability
     * @return decoded first row, or `null` when no row exists and [required] is false
     * @throws NoSuchElementException when no row exists and [required] is true
     */
    fun first(
        wrapper: KronosDataSourceWrapper?,
        targetType: KType,
        queryType: QueryType = First,
        required: Boolean = !targetType.isMarkedNullable,
        targetTypeInfo: StaticTypeInfo? = null
    ): Any? = executeFirst(wrapper, queryType, required, taskForResult(targetType, targetTypeInfo))

    /**
     * Execute a private first-row task. A direct terminal has no separate plan
     * to read when a hook or driver rewrites the SQL. Save its diagnostic text
     * before dispatch. A reusable plan still exposes local hook edits on error.
     */
    @JvmSynthetic
    internal fun executeFirst(
        wrapper: KronosDataSourceWrapper?,
        queryType: QueryType,
        required: Boolean,
        task: KronosAtomicQueryTask
    ): Any? {
        val originalSql = if (task === atomicTask) task.sql else null
        val result = executeQuery(wrapper, queryType, task) { dataSource, queryTask ->
            dataSource.first(queryTask)
        }
        if (result == null && required) {
            throw NoSuchElementException("No result found for query: ${originalSql ?: atomicTask.sql}")
        }
        return result
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    fun <T> first(mapper: (KronosRow) -> T): T = first<T>(wrapper, mapper)

    /**
     * Executes the query and maps its first active database row.
     *
     * The wrapper advances at most one row. An empty result raises [NoSuchElementException].
     */
    fun <T> first(
        wrapper: KronosDataSourceWrapper? = null,
        mapper: (KronosRow) -> T
    ): T {
        return when (val result = firstRow(wrapper, mapper)) {
            KronosRowFirstResult.Empty -> throw NoSuchElementException("No result found for query: ${atomicTask.sql}")
            is KronosRowFirstResult.Present -> result.value
        }
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstOrNullInContext")
    fun <T> firstOrNull(mapper: (KronosRow) -> T): T? = firstOrNull<T>(wrapper, mapper)

    /** Executes the query and maps its first active database row, or returns null when no row exists. */
    fun <T> firstOrNull(
        wrapper: KronosDataSourceWrapper? = null,
        mapper: (KronosRow) -> T
    ): T? {
        return when (val result = firstRow(wrapper, mapper)) {
            KronosRowFirstResult.Empty -> null
            is KronosRowFirstResult.Present -> result.value
        }
    }

    private fun <T> firstRow(
        wrapper: KronosDataSourceWrapper?,
        mapper: (KronosRow) -> T
    ): KronosRowFirstResult<T> {
        requireKronosRowMapping()
        var rowResult: KronosRowFirstResult<T>? = null
        executeQuery(wrapper, First) { dataSource, queryTask ->
            val result = dataSource.requireKronosRowMapping().first(queryTask, mapper)
            rowResult = result
            when (result) {
                KronosRowFirstResult.Empty -> null
                is KronosRowFirstResult.Present -> result.value
            }
        }
        return checkNotNull(rowResult)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapListInContext")
    fun toMapList(): List<Map<String, Any?>> = toMapList(wrapper)

    /** Returns every row as a raw, string-keyed map without a declared value type. */
    @Suppress("UNCHECKED_CAST")
    fun toMapList(wrapper: KronosDataSourceWrapper? = null): List<Map<String, Any?>> {
        return toList(wrapper, MapTargets.row, ToMapList, null) as List<Map<String, Any?>>
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    inline fun <reified T> toList(targetTypeInfo: StaticTypeInfo? = null): List<T> =
        toList<T>(wrapper, targetTypeInfo)

    /** Executes and decodes every row using the complete reified type [T]. */
    @Suppress("UNCHECKED_CAST")
    inline fun <reified T> toList(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<T> {
        return toList(wrapper, typeOf<T>(), ToList, targetTypeInfo) as List<T>
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapInContext")
    fun toMap(): Map<String, Any?> = toMap(wrapper)

    /**
     * Returns the first row as a raw map.
     *
     * @throws NoSuchElementException when the query returns no rows
     */
    @Suppress("UNCHECKED_CAST")
    fun toMap(wrapper: KronosDataSourceWrapper? = null): Map<String, Any?> {
        return first(wrapper, MapTargets.row, ToMap, required = true, targetTypeInfo = null) as Map<String, Any?>
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapOrNullInContext")
    fun toMapOrNull(): Map<String, Any?>? = toMapOrNull(wrapper)

    /** Returns the first row as a raw map, or `null` when the query returns no rows. */
    @Suppress("UNCHECKED_CAST")
    fun toMapOrNull(wrapper: KronosDataSourceWrapper? = null): Map<String, Any?>? {
        return first(wrapper, MapTargets.optionalRow, ToMap, required = false, targetTypeInfo = null) as Map<String, Any?>?
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    inline fun <reified T> first(targetTypeInfo: StaticTypeInfo? = null): T = first<T>(wrapper, targetTypeInfo)

    /**
     * Decodes the first row using the complete reified type [T].
     *
     * @throws NoSuchElementException when the query returns no rows
     */
    @Suppress("UNCHECKED_CAST")
    inline fun <reified T> first(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): T {
        return first(wrapper, typeOf<T>(), targetTypeInfo = targetTypeInfo) as T
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstOrNullInContext")
    inline fun <reified T> firstOrNull(targetTypeInfo: StaticTypeInfo? = null): T? =
        firstOrNull<T>(wrapper, targetTypeInfo)

    /** Decodes the first row as nullable [T], returning `null` for an empty result. */
    inline fun <reified T> firstOrNull(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): T? {
        return first(wrapper, typeOf<T?>(), First, false, targetTypeInfo) as T?
    }

    internal fun requireKronosRowMapping() {
        if (!supportsKronosRowMapping) {
            throw UnsupportedOperationException("KronosRow mapping does not support cascade queries")
        }
    }

    companion object {
        fun KronosAtomicQueryTask.toKronosQueryTask(): KronosQueryTask {
            return KronosQueryTask(this)
        }
    }

    operator fun component1(): String {
        return atomicTask.sql
    }

    operator fun component2(): Map<String, Any?> {
        return atomicTask.paramMap
    }

    operator fun component3() = this
}

/** Materialize the two fixed map signatures only when a map terminal is used. */
private object MapTargets {
    val row = typeOf<Map<String, Any?>>()
    val optionalRow = typeOf<Map<String, Any?>?>()
}
