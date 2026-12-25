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

import com.kotlinorm.beans.parser.NamedParameterUtils.DialectBindings
import com.kotlinorm.beans.parser.NamedParameterUtils.groupingLayout
import com.kotlinorm.beans.parser.ParsedSql
import com.kotlinorm.interfaces.KAtomicActionTask

/**
 * Freeze all groups before executing any callbacks. A change to an unrelated statement
 * must not reorder adjacent writes. Each group shares one set of parameter type hints.
 */
internal fun List<KronosAtomicActionTask>.adjacentActions(): List<KAtomicActionTask> = buildList {
    var group: ActionGroup? = null
    for (task in this@adjacentActions) {
        val current = group
        if (current == null || !current.append(task)) {
            if (current != null) add(current.action())
            group = ActionGroup(task)
        }
    }
    group?.let { add(it.action()) }
}

/** Collect only values after the first row. Keep singletons intact for generated key callbacks. */
private class ActionGroup(private val first: KronosAtomicActionTask) {
    private val rows = mutableListOf(first.paramMap)
    private var hints = JdbcParameterTypeHints.from(first.stash)
    private var shape: ParsedSql? = null

    /** Only JDBC type hints may be merged. Other extension state belongs to its own task. */
    private fun matchesMetadata(task: KronosAtomicActionTask): Boolean {
        val left = first.stash
        val right = task.stash
        if (left == right) return true
        val hintKey = JdbcParameterTypeHints.STASH_KEY
        if (hintKey !in left && hintKey !in right) return false
        val leftSize = left.size - if (hintKey in left) 1 else 0
        val rightSize = right.size - if (hintKey in right) 1 else 0
        return leftSize == rightSize && left.all { (key, value) ->
            key == hintKey || (key in right && right[key] == value)
        }
    }

    /** Compare both JDBC text and ordered placeholder names, including dialect-owned layouts. */
    private fun matchesLayout(task: KronosAtomicActionTask): Boolean {
        val lists = first.listParameterOccurrences
        if (lists != task.listParameterOccurrences) return false
        if (lists.isEmpty() && first.paramMap !is DialectBindings && task.paramMap !is DialectBindings) return true
        val initial = shape ?: groupingLayout(first.sql, first.paramMap, lists)?.also { shape = it } ?: return false
        val next = groupingLayout(task.sql, task.paramMap, lists) ?: return false
        return initial.jdbcSql == next.jdbcSql && initial.jdbcParameterNames == next.jdbcParameterNames
    }

    /**
     * A later NULL may be the first row that knows the JDBC type for a parameter.
     * Merge missing hints without changing the source tasks. Conflicting declarations
     * start another group so the driver never receives a type from a different column.
     */
    fun append(task: KronosAtomicActionTask): Boolean {
        if (task.sql != first.sql || task.operationType != first.operationType) return false
        // Generated identities must be returned to the originating action and its callbacks.
        if (first.generatedKeyField != null || task.generatedKeyField != null) return false
        if (!matchesMetadata(task) || !matchesLayout(task)) return false
        val next = JdbcParameterTypeHints.from(task.stash)
        if (next.isNotEmpty()) {
            if (next.any { (name, type) -> name in hints && hints[name] != type }) return false
            if (next.keys.any { it !in hints }) hints = hints + next
        }
        rows.add(task.paramMap)
        return true
    }

    /** Preserve the first task's extension metadata. Only type hints describe the entire batch. */
    fun action(): KAtomicActionTask {
        if (rows.size == 1) return first
        val stash = first.stash.toMutableMap()
        if (hints.isNotEmpty()) stash[JdbcParameterTypeHints.STASH_KEY] = hints
        return KronosAtomicBatchTask(
            first.sql, rows.toTypedArray(), first.operationType, first.statement, stash = stash,
            generatedKeyField = first.generatedKeyField,
            listParameterOccurrences = first.listParameterOccurrences
        )
    }
}
