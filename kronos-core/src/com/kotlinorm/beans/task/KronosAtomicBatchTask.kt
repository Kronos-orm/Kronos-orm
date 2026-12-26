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

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils.DialectBindings
import com.kotlinorm.beans.parser.NamedParameterUtils.buildValueArray
import com.kotlinorm.beans.parser.NamedParameterUtils.parseBatch
import com.kotlinorm.beans.parser.NamedParameterUtils.parseSqlStatement
import com.kotlinorm.beans.parser.ParsedSql
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KBatchTask
import com.kotlinorm.syntax.statement.SqlStatement

/**
 * Batch execution metadata for one SQL shape and zero or more parameter maps.
 *
 * Every entry in [paramMapArr] is parsed independently with the same SQL and list-expansion
 * occurrence metadata. Callers must ensure all parsed entries produce a compatible JDBC SQL
 * shape before passing the task to a wrapper. [parsed] is intentionally unsupported because
 * a batch has multiple parameter sequences; use [parsedSqlArr] for lossless metadata.
 *
 * @property sql named-parameter SQL shared by every batch entry
 * @property paramMapArr parameter maps in execution order; `null` represents an empty batch
 * @property operationType action operation classification
 * @property statement optional structured statement that produced [sql]
 * @property stash mutable operation-local metadata shared with the data-source wrapper
 * @property generatedKeyField identity field whose generated value should be captured
 * @property generatedKeys raw generated values when a wrapper supports them for this batch
 * @property lastInsertId numeric representation of the first generated key, when available
 * @property listParameterOccurrences named-parameter occurrence indexes eligible for expansion
 */
data class KronosAtomicBatchTask(
    override val sql: String,
    override val paramMapArr: Array<Map<String, Any?>>? = null,
    override val operationType: KOperationType = KOperationType.UPDATE,
    override val statement: SqlStatement? = null,
    override val stash: MutableMap<String, Any?> = mutableMapOf(),
    override var generatedKeyField: Field? = null,
    override val generatedKeys: MutableList<Any?> = mutableListOf(),
    override var lastInsertId: Long? = null,
    val listParameterOccurrences: Set<Int> = emptySet()
) : KAtomicActionTask, KBatchTask {

    /** Common execution view used by a platform adapter. */
    val executionEntries: List<Map<String, Any?>>
        get() = paramMapArr?.toList() ?: emptyList()

    @Deprecated("Please use 'paramMapArr' instead.")
    override val paramMap: Map<String, Any?> = mapOf()

    override fun parsed(): ParsedSql {
        throw UnsupportedOperationException("Please use `parsedArr()` instead of `parsed()`")
    }

    internal companion object {
        private const val MAX_UTF8_BYTES_PER_CHAR = 4L
        private const val ESTIMATED_SCALAR_BYTES = 16L
        const val MAX_ROWS = 512
        const val MAX_BINDINGS = 8192
        const val MAX_ESTIMATED_BYTES = 4L * 1024 * 1024
    }

    /**
     * Validate all binding layouts before the first driver call. Chunk limits bound the
     * adapter's working set. A single oversized row stays intact. Scalar rows share the
     * lexical layout, while dialect-specific offsets and list widths need a per-row check.
     */
    @OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
    fun planBatch(): BatchPlan? {
        val entries = paramMapArr?.takeIf { it.isNotEmpty() } ?: return null
        val first = parseSqlStatement(sql, entries.first(), listParameterOccurrences)
        val names = first.jdbcNamesForExecution()
        val ordinary = listParameterOccurrences.isEmpty() && entries.first() !is DialectBindings
        var snapshots: MutableMap<Int, Array<Any?>>? = null

        // Only retain rows whose input cannot be traversed again at driver binding time.
        fun valuesAt(index: Int): Array<Any?> {
            if (index == 0) return first.jdbcValuesForExecution()
            // Only ordinary scalar rows share a layout without comparing their parsed offsets.
            if (ordinary && entries[index] !is DialectBindings) return buildValueArray(first, entries[index])
            snapshots?.get(index)?.let { return it }
            val parsed = parseSqlStatement(sql, entries[index], listParameterOccurrences)
            require(parsed.jdbcSql == first.jdbcSql && parsed.jdbcNamesForExecution() == names) {
                "Batch entry $index must have the same expanded SQL and binding shape as entry 0"
            }
            val values = parsed.jdbcValuesForExecution()
            if (parsed.hasIterableSnapshot) {
                val saved = snapshots ?: mutableMapOf<Int, Array<Any?>>().also { snapshots = it }
                saved[index] = values
            }
            return values
        }

        val chunks = mutableListOf<IntRange>()
        var start = 0
        var bytes = 0L
        for (index in entries.indices) {
            val values = valuesAt(index)
            val size = values.sumOf { value ->
                when (value) {
                    is ByteArray -> value.size.toLong()
                    is String -> value.length * MAX_UTF8_BYTES_PER_CHAR
                    else -> ESTIMATED_SCALAR_BYTES
                }
            }
            val rows = index - start
            val full = rows >= MAX_ROWS || (rows + 1L) * names.size > MAX_BINDINGS || bytes + size > MAX_ESTIMATED_BYTES
            if (rows > 0 && full) {
                chunks += start until index
                start = index
                bytes = 0
            }
            bytes += size
        }
        chunks += start..entries.lastIndex
        return BatchPlan(first.jdbcSql, names, chunks, entries.size, ::valuesAt)
    }

    /** Values bind on demand except for single-pass iterables retained during shape validation. */
    class BatchPlan internal constructor(
        val jdbcSql: String,
        val names: List<String>,
        val chunks: List<IntRange>,
        val size: Int,
        val values: (Int) -> Array<Any?>
    )

    /**
     * Returns the legacy batch representation of shared JDBC SQL and ordered value arrays.
     *
     * @return shared JDBC SQL, or `null` for an empty batch, paired with each value array
     */
    fun parsedArr() = parsedSqlArr().let {
        Pair(it.firstOrNull()?.jdbcSql, it.map { parsedSql -> parsedSql.jdbcParamList })
    }

    /**
     * Parses every parameter map while preserving JDBC parameter names alongside values.
     *
     * @return parsed statements in the same order as [paramMapArr], or an empty list
     */
    fun parsedSqlArr(): List<ParsedSql> =
        paramMapArr?.let { parseBatch(sql, it, listParameterOccurrences) } ?: emptyList()

    /**
     * Checks if this object is equal to another object.
     *
     * @param other the object to compare to
     * @return true if the objects are equal, false otherwise
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KronosAtomicBatchTask) return false

        if (sql != other.sql) return false
        if (paramMapArr != null) {
            if (other.paramMapArr == null) return false
            if (!paramMapArr.contentEquals(other.paramMapArr)) return false
        } else if (other.paramMapArr != null) return false
        if (operationType != other.operationType) return false

        return true
    }

    /**
     * Calculates the hash code value for the object.
     *
     * @return the hash code value of the object.
     */
    override fun hashCode(): Int {
        var result = sql.hashCode()
        result = 31 * result + (paramMapArr?.contentHashCode() ?: 0)
        result = 31 * result + operationType.hashCode()
        return result
    }
}
