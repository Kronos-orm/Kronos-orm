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
import kotlin.jvm.JvmName

/**
 * Transactional execution facade for an ordered sequence of atomic mutation tasks.
 *
 * Adjacent tasks with compatible SQL and binding metadata are combined into a JDBC batch; non-adjacent tasks
 * retain their original execution order. The aggregate result sums affected rows and exposes
 * the final executed task's insert id and stash.
 */
class KronosActionTask {
    /** Ordered atomic mutations that will execute in one transaction. */
    internal val atomicTasks: MutableList<KronosAtomicActionTask> = mutableListOf()

    // A prepared plan remains visible for inspection, but retries must not append to it.
    private var originalTasks: List<KronosAtomicActionTask>? = null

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

    /**
     * Prepare a child against its own task list before copying mutations into the parent.
     * Completion hooks run in append order and receive the same final aggregate result.
     */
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

    /** Prepare a fresh hook receiver for each execution, including nested action merges. */
    private fun prepare(wrapper: KronosDataSourceWrapper): KronosActionTask {
        val hook = beforeExecute ?: return this
        val initial = originalTasks ?: atomicTasks.toList().also { originalTasks = it }
        val plan = KronosActionTask()
        plan.atomicTasks.addAll(initial)
        plan.afterExecute = afterExecute
        hook.invoke(plan, wrapper)
        return plan
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    /**
     * Run hooks and mutations inside one transaction, including an empty action.
     * Preparation may add, replace or remove statements, so only the prepared list
     * determines whether SQL grouping is necessary.
     */
    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult =
        actionTransaction(wrapper) { dataSource ->
            val plan = prepare(dataSource)
            // Keep the final prepared list observable after fallback UPSERT and cascade hooks.
            if (plan !== this) {
                atomicTasks.clear()
                atomicTasks.addAll(plan.atomicTasks)
            }
            val result = when (plan.atomicTasks.size) {
                0 -> KronosOperationResult()
                1 -> plan.atomicTasks.first().executeAndAggregate(dataSource)
                else -> plan.executeGroups(dataSource)
            }
            plan.afterExecute?.invoke(result, dataSource)
            result
        }

    /**
     * Materialize every adjacent SQL group before execution so an action event cannot
     * change the grouping or parameter selection of a later batch. Only the last
     * result supplies the generated key and stash, while all groups contribute rows.
     */
    private fun executeGroups(dataSource: KronosDataSourceWrapper): KronosOperationResult {
        val groups = atomicTasks.adjacentActions()
        // Keep only the most recent result. At least one group exists on this path.
        var last = groups.first().execute(dataSource)
        var rows = last.affectedRows
        var unknown = last.unknownRowCountEntries
        for (index in 1 until groups.size) {
            last = groups[index].execute(dataSource)
            rows += last.affectedRows
            unknown += last.unknownRowCountEntries
        }
        return last.aggregate(rows, unknown)
    }

    companion object {
        fun List<KronosAtomicActionTask>.toKronosActionTask(): KronosActionTask {
            return KronosActionTask().also {
                it.atomicTasks.addAll(this)
            }
        }

        /** Keep the original task so generated keys and binding hints remain observable by its caller. */
        fun KronosAtomicActionTask.toKronosActionTask(): KronosActionTask =
            KronosActionTask().also { it.atomicTasks.add(this) }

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

/**
 * Immediate non-cascading mutations have no mutable action list or completion hooks.
 * Execute the same single-task branch without allocating a list, its backing array
 * and a facade for every mutation.
 */
internal fun KronosAtomicActionTask.executeSingleAction(wrapper: KronosDataSourceWrapper?): KronosOperationResult =
    actionTransaction(wrapper) { dataSource -> executeAndAggregate(dataSource) }

/** Keep nested transactions, retry callbacks and failures under the wrapper's control. */
private inline fun actionTransaction(
    wrapper: KronosDataSourceWrapper?,
    crossinline action: (KronosDataSourceWrapper) -> KronosOperationResult
): KronosOperationResult {
    val dataSource = wrapper.orDefault()
    return dataSource.transact { action(dataSource) }
}

/** Atomic execution still dispatches action events, generated keys and logging exactly once per attempt. */
private fun KronosAtomicActionTask.executeAndAggregate(dataSource: KronosDataSourceWrapper): KronosOperationResult =
    execute(dataSource).aggregate()

/** Keep the result exposed to atomic logging separate from mutable completion-hook output. */
private fun KronosOperationResult.aggregate(
    rows: Int = affectedRows, unknown: Int = unknownRowCountEntries
): KronosOperationResult = KronosOperationResult(rows, lastInsertId).also {
    it.unknownRowCountEntries = unknown
    it.stash.putAll(stash)
}
