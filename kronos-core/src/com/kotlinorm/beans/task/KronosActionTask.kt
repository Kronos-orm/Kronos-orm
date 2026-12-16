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

package com.kotlinorm.beans.task

import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.execute

/**
 * Transactional execution facade for an ordered sequence of atomic mutation tasks.
 *
 * Adjacent tasks with compatible expanded SQL and bindings are combined into a JDBC batch; non-adjacent tasks
 * retain their original execution order. The aggregate result sums affected rows and exposes
 * the final executed task's insert id and stash.
 */
class KronosActionTask {
    /** Ordered atomic mutations that will execute in one transaction. */
    internal val atomicTasks: MutableList<KronosAtomicActionTask> = mutableListOf()

    // The last materialized tasks remain inspectable (including fallback UPSERT metadata).
    // Each new execution starts from the unmodified plan captured before the first hook.
    private val originalTasks: List<KronosAtomicActionTask> by lazy { atomicTasks.toList() }

    /** Hook invoked before this task is materialized for execution. */
    private var beforeExecute: (KronosActionTask.(KronosDataSourceWrapper) -> Unit)? = null

    /** Hook invoked with the aggregate result after all mutations complete successfully. */
    var afterExecute: (KronosOperationResult.(KronosDataSourceWrapper) -> Unit)? =
        null

    /** Replaces the before-execute hook and returns this task for fluent configuration. */
    fun doBeforeExecute(beforeExecute: KronosActionTask.(KronosDataSourceWrapper) -> Unit): KronosActionTask {
        this.beforeExecute = beforeExecute
        return this
    }

    /** Replaces or clears the after-execute hook and returns this task. */
    fun doAfterExecute(afterExecute: (KronosOperationResult.(KronosDataSourceWrapper) -> Unit)?): KronosActionTask {
        this.afterExecute = afterExecute
        return this
    }

    internal fun appendPrepared(
        task: KronosActionTask,
        wrapper: KronosDataSourceWrapper,
        transform: (KronosAtomicActionTask) -> KronosAtomicActionTask = { it }
    ) {
        val prepared = task.prepare(wrapper)
        prepared.atomicTasks.mapTo(atomicTasks, transform)
        val currentAfterExecute = afterExecute
        val nextAfterExecute = prepared.afterExecute
        if (nextAfterExecute != null) {
            afterExecute = { dataSource ->
                currentAfterExecute?.invoke(this, dataSource)
                nextAfterExecute.invoke(this, dataSource)
            }
        }
    }

    // Hooks may replace the entire plan or append further hooks. Keep the original reusable.
    private fun prepare(wrapper: KronosDataSourceWrapper): KronosActionTask {
        val hook = beforeExecute ?: return this
        return KronosActionTask().also { plan ->
            plan.atomicTasks.addAll(originalTasks)
            plan.afterExecute = afterExecute
            hook.invoke(plan, wrapper)
        }
    }

    private fun KronosAtomicActionTask.compatibleWith(first: KronosAtomicActionTask): Boolean =
        sql == first.sql && operationType == first.operationType &&
            generatedKeyField == null && first.generatedKeyField == null &&
            listParameterOccurrences == first.listParameterOccurrences && stash == first.stash

    private fun groupEnd(start: Int, first: KronosAtomicActionTask): Int {
        val shape = if (first.listParameterOccurrences.isEmpty()) null else first.parsed()
        var end = start + 1
        while (end < atomicTasks.size && atomicTasks[end].compatibleWith(first)) {
            if (shape != null) {
                val next = atomicTasks[end].parsed()
                if (next.jdbcSql != shape.jdbcSql || next.jdbcParameterNames != shape.jdbcParameterNames) break
            }
            end++
        }
        return end
    }

    private fun executeGroups(wrapper: KronosDataSourceWrapper): KronosOperationResult {
        var start = 0
        var total = 0
        var unknown = 0
        var last: KronosOperationResult? = null
        while (start < atomicTasks.size) {
            val first = atomicTasks[start]
            val end = groupEnd(start, first)
            val task = if (end == start + 1) first else KronosAtomicBatchTask(
                first.sql, Array(end - start) { atomicTasks[start + it].paramMap },
                first.operationType, first.statement, stash = first.stash.toMutableMap(),
                listParameterOccurrences = first.listParameterOccurrences
            )
            last = task.execute(wrapper)
            total += last.affectedRows
            unknown += last.unknownRowCountEntries
            start = end
        }
        return KronosOperationResult(total, last?.lastInsertId).also { result ->
            result.unknownRowCountEntries = unknown
            last?.let { result.stash.putAll(it.stash) }
            afterExecute?.invoke(result, wrapper)
        }
    }

    /**
     * Executes all atomic tasks in one transaction.
     *
     * @param wrapper wrapper to use, or `null` to resolve the configured default
     * @return aggregate affected rows, final insert id, and final task stash
     */
    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult {
        val dataSource = wrapper.orDefault()
        return dataSource.transact {
            val plan = prepare(dataSource)
            if (plan !== this@KronosActionTask) {
                atomicTasks.clear()
                atomicTasks.addAll(plan.atomicTasks)
            }
            plan.executeGroups(dataSource)
        } as KronosOperationResult
    }

    companion object {
        fun List<KronosAtomicActionTask>.toKronosActionTask(): KronosActionTask {
            return KronosActionTask().also {
                it.atomicTasks.addAll(this)
            }
        }

        /**
         * Wraps one atomic task and copies its stash into the wrapped task.
         *
         * @return a new action task containing this atomic task
         */
        fun KronosAtomicActionTask.toKronosActionTask(): KronosActionTask {
            return KronosActionTask().also {
                it.atomicTasks.add(this)
                it.atomicTasks.forEach { task -> task.stash.putAll(stash) }
            }
        }

        /**
         * Concatenates action tasks while preserving atomic-task order and hooks.
         *
         * @return a new action task containing all source tasks
         */
        fun List<KronosActionTask>.merge(): KronosActionTask {
            return KronosActionTask().apply {
                atomicTasks.addAll(flatMap { it.atomicTasks })
                if (any { it.beforeExecute != null }) {
                    beforeExecute = { wrapper ->
                        atomicTasks.clear()
                        this@merge.forEach { appendPrepared(it, wrapper) }
                    }
                } else if (any { it.afterExecute != null }) {
                    afterExecute = { wrapper -> this@merge.forEach { it.afterExecute?.invoke(this, wrapper) } }
                }
            }
        }
    }

    private val firstTask get() = atomicTasks.firstOrNull()

    operator fun component1(): String {
        return firstTask?.sql ?: ""
    }

    operator fun component2(): Map<String, Any?> {
        return firstTask?.paramMap ?: mapOf()
    }

    operator fun component3(): MutableList<KronosAtomicActionTask> {
        return atomicTasks
    }
}
