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

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils.parseSqlStatement
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.ConflictingResultColumnLabels
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.wrappers.hasFixedResultLabels
import kotlin.reflect.KType

/**
 * Immutable execution metadata for one query, apart from the mutable SQL text and stash.
 *
 * [targetType] is the logical result type consumed by the data-source wrapper. The
 * [resultColumns] map carries projection metadata to the single decode boundary; its keys
 * are planned result labels and therefore may not differ only by case. [stash] transports
 * operation-local binding metadata and is forwarded unchanged to the JDBC statement context.
 *
 * [listParameterOccurrences] identifies named-parameter occurrences that may expand to
 * multiple JDBC positions. It is interpreted together with [paramMap] by [parsed].
 *
 * @property sql named-parameter SQL to execute
 * @property paramMap values keyed by SQL parameter name
 * @property operationType query operation classification
 * @property statement optional structured query that produced [sql]
 * @property targetType complete logical result type, including generic arguments and nullability
 * @property stash mutable operation-local metadata shared with the data-source wrapper
 * @property resultColumns exact planned result labels and their logical decode metadata
 * @property listParameterOccurrences named-parameter occurrence indexes eligible for expansion
 * @property targetTypeInfo compiler-generated static metadata for [targetType], when available
 * @throws ConflictingResultColumnLabels when distinct metadata keys differ only by case
 */
data class KronosAtomicQueryTask(
    override var sql: String,
    override val paramMap: Map<String, Any?> = mapOf(),
    override val operationType: KOperationType = KOperationType.SELECT,
    override val statement: SqlQuery? = null,
    override val targetType: KType,
    override val stash: MutableMap<String, Any?> = mutableMapOf(),
    @InternalKronosApi
    override val resultColumns: Map<String, ResultColumnMetadata> = emptyMap(),
    val listParameterOccurrences: Set<Int> = emptySet(),
    override val targetTypeInfo: StaticTypeInfo? = null
) : KAtomicQueryTask {

    init {
        when {
            resultColumns.size <= 1 || resultColumns is CheckedResultColumns -> Unit
            resultColumns is ProjectionResultColumns -> resultColumns.checkLabels()
            else -> checkTaskLabels(resultColumns)
        }
    }

    /**
     * Materializes named SQL and parameters into the exact JDBC SQL, value order, and
     * parameter-name order used by binding.
     *
     * @return parsed JDBC statement metadata for this query
     */
    override fun parsed() = parseSqlStatement(sql, paramMap, listParameterOccurrences)
}

/**
 * A constructor's expression arguments have no entity target to merge. Store
 * up to two source descriptors directly, keeping labels detached from mutable
 * fields. JDBC normally reads by exact label and never requests the entries.
 */
internal class ProjectionResultColumns(
    private val first: ResultColumnMetadata,
    private val second: ResultColumnMetadata?
) : AbstractMap<String, ResultColumnMetadata>() {
    private val firstLabel = requireNotNull(first.columnLabel)
    private val secondLabel = second?.let { requireNotNull(it.columnLabel) }

    override val size: Int get() = if (second == null) 1 else 2
    override fun containsKey(key: String): Boolean = get(key) != null
    override fun get(key: String): ResultColumnMetadata? = when (key) {
        firstLabel -> first
        secondLabel -> second
        else -> null
    }

    // Materialize a read-only ordered view only for explicit map iteration.
    override val entries get() = buildMap {
        put(firstLabel, first)
        if (secondLabel != null && second != null) put(secondLabel, second)
    }.entries

    /** Keep the same lowercase comparison and exception order as wider projections. */
    fun checkLabels() {
        if (secondLabel != null && firstLabel.lowercase() == secondLabel.lowercase()) {
            throw ConflictingResultColumnLabels(listOf(firstLabel, secondLabel))
        }
    }
}

/**
 * A planner-owned immutable map has unique exact keys. If every label is
 * lowercase ASCII already, folding cannot introduce any new equality. Keep
 * custom maps on their original single traversal, including observable views.
 */
private fun checkTaskLabels(columns: Map<String, ResultColumnMetadata>) {
    val labels = columns.keys
    if (columns.hasFixedResultLabels() && labels.all { it.isFoldedAscii() }) return
    checkResultLabels(labels)
}

/** Non-ASCII labels need full Unicode lowercasing, which can change the string length. */
private fun String.isFoldedAscii(): Boolean {
    for (character in this) if (character > '\u007f' || character in 'A'..'Z') return false
    return true
}

/**
 * A valid projection only needs a set of normalized labels. Build diagnostic groups
 * on failure so several collisions still report the first group in declaration order.
 */
private fun checkResultLabels(labels: Set<String>) {
    val seen = HashSet<String>(labels.size + labels.size / HASH_CAPACITY_DIVISOR + 1)
    for (label in labels) {
        if (!seen.add(label.lowercase())) {
            val first = labels.groupBy(String::lowercase).values.first { it.size > 1 }
            throw ConflictingResultColumnLabels(first)
        }
    }
}

/**
 * Only this immutable map can carry a completed label check between tasks. The
 * underlying fields are the original metadata objects. Their declared type and
 * storage are fixed, but a change of property name requires a fresh label map.
 */
@OptIn(InternalKronosApi::class)
internal class CheckedResultColumns(fields: List<Field>) : AbstractMap<String, ResultColumnMetadata>() {
    private val labels = Array(fields.size) { fields[it].name }
    private val byLabel = buildMap {
        fields.forEachIndexed { index, field ->
            val label = labels[index]
            put(label, ResultColumnMetadata(requireNotNull(field.kType), field, columnLabel = label))
        }
    }

    init {
        if (byLabel.size > 1) checkResultLabels(byLabel.keys)
    }

    override val entries get() = byLabel.entries
    override fun get(key: String): ResultColumnMetadata? = byLabel[key]
    override fun containsKey(key: String): Boolean = byLabel.containsKey(key)

    /** Compare captured strings, not mutable field references, before reusing a checked label set. */
    fun matches(fields: List<Field>): Boolean = labels.indices.all { labels[it] == fields[it].name }
}

// At the default load factor, reserve one extra bucket for every three entries.
private const val HASH_CAPACITY_DIVISOR = 3
