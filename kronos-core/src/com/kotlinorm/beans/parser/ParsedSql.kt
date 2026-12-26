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

package com.kotlinorm.beans.parser

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.parser.NamedParameterUtils.buildRowValues
import com.kotlinorm.exceptions.InvalidDataAccessApiUsageException
import com.kotlinorm.beans.parser.NamedParameterUtils.buildParameterNameList
import com.kotlinorm.beans.parser.NamedParameterUtils.substituteNamedParameters
import kotlin.concurrent.Volatile

/**
 * Created by OUSC on 2022/11/4 14:09
 *
 * Codes based on <a href="https://github.com/spring-projects/spring-framework/blob/main/spring-jdbc/src/main/java/org/springframework/jdbc/support/ParsedSql.java">ParsedSql</a>
 *
 * All rights reserved.
 */
class ParsedSql(
    var originalSql: String = "", var paramMap: Map<String, Any?> = mapOf(),
    parameterNames: MutableList<String> = ArrayList(),
    parameterIndexes: MutableList<IntArray> = ArrayList(),
    var namedParameterCount: Int = 0,
    var unnamedParameterCount: Int = 0,
    var totalParameterCount: Int = 0,
    var jdbcSql: String = "",
    var listParameterOccurrences: Set<Int> = emptySet()
) {
    private var names = parameterNames
    private var indexes = parameterIndexes
    private var layout: ParameterLayout? = null
    private var cacheKey: String? = null

    /** Expose writable metadata only to callers who request it. The cache owns the originals. */
    var parameterNames: MutableList<String>
        get() {
            if (names === layout?.names) names = names.toMutableList()
            return names
        }
        set(value) { names = value }

    /** Copy each range too, since editing an IntArray would otherwise change future executions. */
    var parameterIndexes: MutableList<IntArray>
        get() {
            if (indexes === layout?.indexes) indexes = indexes.mapTo(ArrayList(indexes.size)) { it.copyOf() }
            return indexes
        }
        set(value) { indexes = value }

    /** The SQL width is fixed at render time. Only mixed rows need per-occurrence widths. */
    internal var renderedSize: Int = 0
    internal var mixedExpansion: MixedExpansion? = null

    internal val bindingNames: List<String> get() = names
    internal val bindingIndexes: List<IntArray> get() = indexes
    internal val scalarNames: List<String>?
        get() = layout?.takeIf { it.names === names }?.parameters?.ordered
    internal val simpleNames: Boolean
        get() = layout?.let { it.names === names && it.simple } == true

    /** A detached name or a width changed before first access needs its own hint. */
    internal fun singleListNames(width: Int): List<String> =
        layout?.takeIf { it.names === names }?.expandedNames(width) ?: RepeatedParameterName(names[0], width)

    // No storage for ordinary Lists or arrays. A single-pass source is materialized once
    // per bound row, never attached to a template in the global statement cache.
    private var iterableSnapshots: MutableList<Pair<Iterable<*>, List<*>>>? = null

    /** A validating batch planner must reuse these values when binding a single-pass input. */
    internal val hasIterableSnapshot: Boolean get() = iterableSnapshots != null

    /** Lists and arrays retain lazy binding. A replaced iterable invalidates the old snapshot. */
    internal fun expansionValue(value: Any?): Any? {
        if (value is Collection<*> || value !is Iterable<*> || cacheKey != null) return value
        val snapshots = iterableSnapshots ?: mutableListOf<Pair<Iterable<*>, List<*>>>().also { iterableSnapshots = it }
        for ((original, values) in snapshots) if (original === value) return values
        return value.toList().also { snapshots.add(value to it) }
    }

    /** Only immutable scalar layouts can be shared with a JDBC operation. */
    @InternalKronosApi
    internal fun scalarLayout(): JdbcParameterLayout? = layout?.scalar

    /**
     * Recheck the current SQL against the indexed list name. A hook may have
     * introduced a second placeholder, a different field, or a nested property.
     * Mutable map views and empty lists retain the normal eager validation path.
     */
    @InternalKronosApi
    internal fun singleListLayout(parameters: IndexedParameters<*>): JdbcParameterLayout? {
        val shared = layout ?: return null
        val name = shared.scalar?.names?.singleOrNull() ?: return null
        val width = parameters.listWidth(name)
        return if (width > 0) shared.expanded(width) else null
    }

    /** Called only on a fresh parser-owned entry, before publishing it in the cache. */
    internal fun prepareLayout(sql: String) {
        cacheKey = sql
        jdbcSql = substituteNamedParameters(this)
        layout = ParameterLayout(this, names, indexes)
    }

    /**
     * Only parser-owned entries have a private layout. Copy manually seeded cache entries
     * once per execution or batch, including each mutable offset pair. Their owner can still
     * edit them between executions without changing previously bound rows.
     */
    internal fun cacheSnapshot(sql: String): ParsedSql {
        // A bound row reinserted under a key is a custom entry, even if its original layout survives.
        if (cacheKey == sql) return this
        return ParsedSql(
            sql, emptyMap(), names.toMutableList(), indexes.mapTo(ArrayList(indexes.size)) { it.copyOf() },
            namedParameterCount, unnamedParameterCount, totalParameterCount
        ).apply { prepareLayout(sql) }
    }

    /** Rendering uses lexical names, independently of any edits to the public cache view. */
    internal val lexicalParameters: SqlParameterNames get() = checkNotNull(layout).parameters

    /**
     * Use only the private layout, including its original counts and normalized offsets.
     * This keeps public metadata edits out of other requests. Scalar placeholder SQL is
     * independent of values, whereas a list's width must be evaluated for each row.
     */
    internal fun bind(parameters: Map<String, Any?>, lists: Set<Int>): ParsedSql {
        val shared = checkNotNull(layout)
        val row = ParsedSql(
            shared.source, parameters, shared.names, shared.indexes, shared.namedCount, shared.unnamedCount,
            shared.totalCount, shared.jdbcSql, lists
        )
        row.layout = shared
        // Keep validation and list expansion eager while JDBC values remain lazy.
        if (lists.isNotEmpty()) row.jdbcSql = shared.expand(row, parameters)
        return row
    }

    val jdbcParamList by lazy {
        buildRowValues(this, paramMap, mixedExpansion)
    }

    /** Parameter names aligned one-to-one with [jdbcParamList], including list expansion. */
    val jdbcParameterNames by lazy {
        buildParameterNameList(this, paramMap)
    }

    /**
     * Verify the array actually materialized by the lazy getter, including values supplied by
     * computed maps. Two IN lists can trade slots without changing the total parameter count.
     * Fail before the driver sees either list and never look up the map a third time.
     */
    @InternalKronosApi
    fun jdbcValuesForExecution(): Array<Any?> {
        val values = jdbcParamList
        if (renderedSize == 0) return values
        if (values.size != renderedSize || mixedExpansion?.mismatch == true ||
            listParameterOccurrences.isEmpty() || names != layout?.names
        ) {
            listShapeChanged()
        }
        return values
    }

    /**
     * Resolve typed-null hints using the widths of the rendered SQL. The public lazy view
     * may reflect subsequent map edits, so execution must never infer names by reading it again.
     */
    @InternalKronosApi
    fun jdbcNamesForExecution(): List<String> {
        if (renderedSize == 0) return jdbcParameterNames
        val original = checkNotNull(layout)
        val mixed = mixedExpansion ?: return original.expandedNames(renderedSize)
            ?: RepeatedParameterName(original.names[0], renderedSize)
        return buildList(renderedSize) {
            original.names.forEachIndexed { index, name ->
                repeat(maxOf(1, mixed.widths[index])) { add(name) }
            }
        }
    }

    /**
     * Add a named parameter parsed from this SQL statement.
     * @param parameterName the name of the parameter
     * @param startIndex the start index in the original SQL String
     * @param endIndex the end index in the original SQL String
     */
    fun addNamedParameter(parameterName: String, startIndex: Int, endIndex: Int) {
        parameterNames.add(parameterName)
        parameterIndexes.add(intArrayOf(startIndex, endIndex))
    }

    /**
     * Exposes the original SQL String.
     */
    override fun toString(): String {
        return originalSql
    }

    operator fun component1(): String {
        return jdbcSql
    }

    operator fun component2(): Array<Any?> {
        return jdbcParamList
    }

}

/** Zero marks a scalar occurrence. Positive numbers are the widths of the rendered lists. */
internal class MixedExpansion(count: Int) {
    val widths = IntArray(count)
    var mismatch = false
        private set

    /** Keep a mismatch until the execution boundary, even if a later list compensates for it. */
    fun observe(index: Int, width: Int) {
        if (index >= widths.size || widths[index] != width) mismatch = true
    }
}

private fun listShapeChanged(): Nothing = throw InvalidDataAccessApiUsageException(
    "SQL list parameter shape changed after rendering. Parse the statement again before binding."
)

/** Immutable positional null hints for IN (:ids), without a repeated array of names. */
private class RepeatedParameterName(val name: String, override val size: Int) : AbstractList<String>() {
    override fun get(index: Int): String {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index, size $size")
        return name
    }
}

/** The parser never hands the shared mutable storage to callers. Public access detaches it first. */
@OptIn(InternalKronosApi::class)
private class ParameterLayout(
    parsed: ParsedSql,
    val names: MutableList<String>,
    val indexes: MutableList<IntArray>
) {
    val source = parsed.originalSql
    val jdbcSql = parsed.jdbcSql
    val namedCount = parsed.namedParameterCount
    val unnamedCount = parsed.unnamedParameterCount
    val totalCount = parsed.totalParameterCount
    val parameters = SqlParameterNames(names)
    val simple = names.none { '.' in it || '[' in it }

    // Reuse the lexical layout, never the publicly editable ParsedSql cache entry.
    // Nested paths and mixed placeholders still require the general parser.
    @InternalKronosApi
    val scalar = if (simple && unnamedCount == 0) JdbcParameterLayout(source, jdbcSql, parameters.ordered) else null

    @Volatile
    private var recent: JdbcParameterLayout? = null

    @Volatile
    private var preceding: JdbcParameterLayout? = null

    /** Alternating widths can reuse both plans without promoting hits or retaining a value. */
    private fun cachedExpansion(width: Int): JdbcParameterLayout? =
        recent?.takeIf { it.names.size == width } ?: preceding?.takeIf { it.names.size == width }

    /** Share only the immutable names. Neither the SQL nor the bindings escape through this list. */
    fun expandedNames(width: Int): List<String>? = cachedExpansion(width)?.names

    /**
     * Keep bounded SQL shapes for repeated IN queries. A single simple list parameter
     * determines all offsets and the resulting SQL width. Never retain the list or its values.
     * Read the parameter once, even for maps with computed entries and oversized batches.
     */
    fun expand(row: ParsedSql, values: Map<String, Any?>): String {
        val width = NamedParameterUtils.singleListWidth(row, values)
            ?: return NamedParameterUtils.renderNamedParameters(row, values, recordWidth = true)
        row.renderedSize = width
        return expanded(width).jdbcSql
    }

    /** Publish SQL and null-hint order atomically. Other widths cannot change an in-flight layout. */
    fun expanded(width: Int): JdbcParameterLayout {
        cachedExpansion(width)?.let { return it }
        val (start, end) = indexes[0]
        // Append from an immutable placeholder run into the final SQL builder.
        // No intermediate repeated string or concatenation for a new list width.
        val sql = if (width <= MAX_CACHED_WIDTH) {
            val markerLength = (width - 1) * PLACEHOLDER_UNIT.length + 1
            buildString(source.length - (end - start) + markerLength) {
                append(source, 0, start)
                append(placeholders, 0, markerLength)
                append(source, end, source.length)
            }
        } else source.replaceRange(start, end, NamedParameterUtils.listPlaceholders(width))
        // Publish immutable hints and SQL together after all map and list access.
        val layout = JdbcParameterLayout(source, sql, RepeatedParameterName(names[0], width))
        if (width <= MAX_CACHED_WIDTH) {
            // Keep only one expansion for large SQL bodies. The two entries are
            // independent immutable snapshots, so racing misses can only evict.
            if (source.length <= MAX_SECONDARY_SQL_LENGTH) preceding = recent
            recent = layout
        }
        return layout
    }

    private companion object {
        const val MAX_CACHED_WIDTH = 256
        const val MAX_SECONDARY_SQL_LENGTH = 8192
        const val PLACEHOLDER_UNIT = "?, "
        val placeholders = PLACEHOLDER_UNIT.repeat(MAX_CACHED_WIDTH)
    }
}

/** A parser-owned copy can be matched by identity. Ordinary caller lists remain untrusted. */
internal class FrozenParameterNames(names: List<String>) : AbstractList<String>(), RandomAccess {
    private val ordered = names.toTypedArray()
    override val size: Int get() = ordered.size
    override fun get(index: Int): String = ordered[index]
}

/** Frozen views shared by renderers and scalar typed-null binding. Repeated occurrences keep their order. */
internal class SqlParameterNames(names: List<String>) {
    val ordered: List<String> = FrozenParameterNames(names)
    val used = buildSet { addAll(names) }
}


/**
 * Immutable SQL and JDBC names for scalar rows or a single expanded IN parameter.
 * Values are supplied after checkout so a hook can still edit the execution's map.
 * A width change must fail before binding, even if another request reused the same SQL.
 */
@InternalKronosApi
class JdbcParameterLayout internal constructor(
    val originalSql: String,
    val jdbcSql: String,
    val names: List<String>
) {
    fun values(parameters: Map<String, Any?>): Array<Any?> {
        if (names !is RepeatedParameterName) return scalarValues(names, parameters)
        val values = NamedParameterUtils.expandedValues(names.name, parameters[names.name])
        if (values.size != names.size) listShapeChanged()
        return values
    }
}

/** Copy once for JDBC ownership. A live mutable map must be read by name. */
internal fun scalarValues(names: List<String>, source: Map<String, Any?>): Array<Any?> {
    if (source is OrderedSqlParameters) source.copyValuesInOrder(names)?.let { return it }
    return Array(names.size) { source[names[it]] }
}
