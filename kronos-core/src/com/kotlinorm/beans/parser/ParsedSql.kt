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

import com.kotlinorm.beans.parser.NamedParameterUtils.buildValueArray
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

    internal val bindingNames: List<String> get() = names
    internal val bindingIndexes: List<IntArray> get() = indexes
    internal val scalarNames: List<String>?
        get() = layout?.takeIf { it.names === names }?.parameters?.ordered
    internal val simpleNames: Boolean
        get() = layout?.let { it.names === names && it.simple } == true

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
        buildValueArray(this, paramMap)
    }

    /** Parameter names aligned one-to-one with [jdbcParamList], including list expansion. */
    val jdbcParameterNames by lazy {
        buildParameterNameList(this, paramMap)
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

/** The parser never hands the shared mutable storage to callers. Public access detaches it first. */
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

    private class Expansion(val width: Int, val sql: String)

    @Volatile
    private var recent: Expansion? = null

    /**
     * Keep one bounded SQL shape for repeated IN queries. A single simple list parameter
     * determines all offsets and the resulting SQL width. Never retain the list or its values.
     * Read the parameter once, even for maps with computed entries and oversized batches.
     */
    fun expand(row: ParsedSql, values: Map<String, Any?>): String {
        val width = NamedParameterUtils.singleListWidth(row, values)
            ?: return substituteNamedParameters(row, values)
        recent?.let { if (it.width == width) return it.sql }
        val (start, end) = indexes[0]
        val sql = source.replaceRange(start, end, NamedParameterUtils.listPlaceholders(width))
        // Publish immutable pairs without holding a lock through the caller's map or list access.
        if (width <= MAX_CACHED_WIDTH) recent = Expansion(width, sql)
        return sql
    }

    private companion object {
        const val MAX_CACHED_WIDTH = 256
    }
}

/** Frozen views shared by renderers and scalar typed-null binding. Repeated occurrences keep their order. */
internal class SqlParameterNames(names: List<String>) {
    val ordered = buildList(names.size) { addAll(names) }
    val used = buildSet { addAll(names) }
}
