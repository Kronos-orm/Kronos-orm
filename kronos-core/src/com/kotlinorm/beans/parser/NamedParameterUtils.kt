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
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.cache.namedSqlCache
import com.kotlinorm.exceptions.InvalidDataAccessApiUsageException
import com.kotlinorm.exceptions.InvalidParameterException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlDialectFamily
import com.kotlinorm.syntax.render.sqlQuotedEnd

/**
 * SQL 命名参数解析工具
 * 
 * 提供 SQL 语句中命名参数的解析和替换功能，支持复杂的路径表达式。
 * 
 * ## 支持的参数格式
 * - 简单参数：`:name` 或 `&name`
 * - 括号参数：`:{name}`
 * - 路径参数：`:user.name`、`:array[0]`、`:records[0].id`
 * - 复杂路径：`:array[0].list[1].map[key].property`
 * 
 * ## 特殊操作符处理
 * - PostgreSQL 类型转换：`::timestamp` 不会被识别为参数
 * - PostgreSQL JSON 操作符：`??`、`?|`、`?&` 不会被识别为参数
 * - 转义冒号：`\:` 会被转换为 `:`
 * 
 * ## 性能优化
 * - 使用缓存避免重复解析相同的 SQL 语句
 * - 迭代实现避免递归调用栈开销
 * - 简单路径快速查找优化
 * 
 * @author OUSC
 * @since 1.0.0
 */
object NamedParameterUtils {
    /** 参数分隔符字符集 */
    private const val PARAMETER_SEPARATORS = "\"':&,;()|=+-*%/\\<>^"
    
    /** 分隔符索引数组大小 */
    private const val SEPARATOR_INDEX_SIZE = 128

    /** 快速查找分隔符的布尔数组索引 */
    private val separatorIndex = BooleanArray(SEPARATOR_INDEX_SIZE).apply {
        PARAMETER_SEPARATORS.forEach { char ->
            this[char.code] = true
        }
    }

    /**
     * 解析 SQL 语句，定位占位符和命名参数
     * 
     * 将 SQL 语句中的命名参数（如 `:name`）解析为 JDBC 占位符（`?`），
     * 并记录参数的位置和名称信息。支持缓存以提高重复解析的性能。
     * 
     * @param sql 原始 SQL 语句
     * @param paramMap 参数映射表
     * @param listParameterOccurrences 需要按列表展开的命名参数出现位置
     * @return 解析后的 SQL 对象，包含 JDBC SQL 和参数信息
     * 
     * @throws InvalidParameterException 当参数声明格式错误时
     * 
     * Example:
     * ```kotlin
     * val sql = "SELECT * FROM users WHERE id = :id AND name = :name"
     * val parsed = parseSqlStatement(sql, mapOf("id" to 1, "name" to "John"))
     * // parsed.jdbcSql = "SELECT * FROM users WHERE id = ? AND name = ?"
     * // parsed.jdbcParamList = [1, "John"]
     * ```
     */
    fun parseSqlStatement(
        sql: String,
        paramMap: Map<String, Any?> = emptyMap(),
        listParameterOccurrences: Set<Int> = emptySet()
    ): ParsedSql = layoutFor(sql, paramMap).bind(paramMap, listParameterOccurrences)

    /**
     * For a scalar SELECT or one expanded list, reuse just the SQL and name order.
     * Look up the current SQL after query hooks. An explicit empty-set identity
     * excludes user-supplied sets whose inspection may itself run user code.
     * Custom tasks retain their own parsed() implementation.
     */
    @InternalKronosApi
    fun jdbcLayout(task: KronosAtomicQueryTask): JdbcParameterLayout? {
        val parameters = task.paramMap as? IndexedParameters<*> ?: return null
        val lists = task.listParameterOccurrences
        if (lists === emptySet<Int>()) return statement(task.sql).scalarLayout()
        // No contains(), size or iteration on user-supplied sets. The immutable
        // renderer marker is the only authority for the single IN shortcut.
        if (lists !== parameters.singleExpansion) return null
        return statement(task.sql).singleListLayout(parameters)
    }

    /** SQL hooks may replace the original SQL. Never apply the old offsets to edited text. */
    private fun layoutFor(sql: String, parameters: Map<String, Any?>): ParsedSql =
        if (parameters is DialectBindings && parameters.sql == sql) parameters.layout else statement(sql)

    /**
     * Only opaque SQL containing dialect-specific delimiters needs the exact JDBC offsets
     * carried past rendering. Ordinary statements keep the existing shared lexical cache.
     * These layouts are private to this execution and never enter the SQL-only cache.
     */
    internal fun dialectLayout(sql: String, dialect: SqlDialect): ParsedSql? {
        val escaped = (!dialect.standardEscapeStrings || dialect.family == SqlDialectFamily.PostgreSql) && '\\' in sql
        val ambiguous = escaped || dialect.family.hasDialectComment(sql) || '[' in sql || '$' in sql
        return if (ambiguous) parseLayout(sql, dialect) else null
    }

    /** Nested block comments and MySQL line comments can hide parameter-like text. */
    private fun SqlDialectFamily.hasDialectComment(sql: String): Boolean = when (this) {
        SqlDialectFamily.PostgreSql, SqlDialectFamily.SqlServer -> "/*" in sql
        SqlDialectFamily.MySql -> '#' in sql
        else -> false
    }

    /** Carry only the detached lexical ranges and this execution's prepared parameters. */
    internal class DialectBindings(
        val sql: String,
        val layout: ParsedSql,
        private val delegate: MutableMap<String, Any?>
    ) : MutableMap<String, Any?> by delegate {
        override fun equals(other: Any?): Boolean = delegate == other
        override fun hashCode(): Int = delegate.hashCode()
        override fun toString(): String = delegate.toString()
    }

    /** Raw occurrence names for renderers. A list parameter still occupies one lexical position. */
    internal fun parameterNames(sql: String): SqlParameterNames = statement(sql).lexicalParameters

    /**
     * Inspect only a repeatable layout when considering adjacent actions for batching.
     * A stream-like iterable must survive until its action actually runs. Keep that
     * action separate instead of consuming a binding just to find a group boundary.
     */
    internal fun groupingLayout(sql: String, row: Map<String, Any?>, lists: Set<Int>): ParsedSql? {
        val layout = layoutFor(sql, row)
        for (position in lists) {
            val name = layout.lexicalParameters.ordered.getOrNull(position) ?: continue
            val input = getValueFromMap(row, name)
            if (input is Iterable<*> && input !is Collection<*>) return null
        }
        return layout.bind(row, lists)
    }

    /**
     * Reuse the ordinary layout within a batch and preserve dialect-specific offsets
     * only on rows furnished by the renderer. Each row still owns its expansion values.
     */
    internal fun parseBatch(sql: String, rows: Array<Map<String, Any?>>, lists: Set<Int>): List<ParsedSql> {
        if (rows.isEmpty()) return emptyList()
        // Dialect-aware rows retain the renderer's layout. All other batch rows
        // share one ordinary lexical parse, including caller-seeded cache entries.
        var common: ParsedSql? = null
        return rows.map { row ->
            val parsed = if (row is DialectBindings) layoutFor(sql, row)
                else common ?: statement(sql).also { common = it }
            parsed.bind(row, lists)
        }
    }

    /**
     * Cache only the lexical structure and scalar placeholder text. Parsing is done outside
     * the cache lock so a long SQL statement cannot delay unrelated lookups. Concurrent
     * misses may produce equivalent layouts, each independent of the caller's parameter map.
     */
    private fun statement(sql: String): ParsedSql {
        namedSqlCache.getByCacheKey(sql, sql)?.let { return it.cacheSnapshot(sql) }
        return parseLayout(sql, null).also { namedSqlCache[sql] = it }
    }

    /** Use Syntax's quote and comment boundaries, retaining Core's JDBC operators and paths. */
    private fun parseLayout(sql: String, dialect: SqlDialect?): ParsedSql {
        val context = ParseContext(sql, dialect)
        parseStatementIterative(context)

        // Keep the original string when no escape sequence changed the offsets.
        val source = if (context.escapes == 0) sql else context.sqlToUse.toString()
        return ParsedSql(source).apply {
            context.parameterList.forEach { addNamedParameter(it.name, it.startIndex, it.endIndex) }
            namedParameterCount = context.namedParameters.size
            unnamedParameterCount = context.unnamedParameterCount
            totalParameterCount = context.totalParameterCount
            prepareLayout(sql)
        }
    }

    /**
     * SQL 解析上下文
     * 
     * 保存解析过程中的状态信息
     * 
     * @property originalSql 原始 SQL 字符串
     * @property statement SQL 字符数组，用于快速访问
     * @property sqlToUse 处理转义后的 SQL
     * @property namedParameters 已发现的唯一参数名集合
     * @property parameterList 参数列表，包含位置信息
     * @property totalParameterCount 总参数数量（包括重复的）
     * @property unnamedParameterCount 未命名参数（?）数量
     * @property escapes 转义字符数量
     */
    private data class ParseContext(
        val originalSql: String,
        val dialect: SqlDialect?,
        val statement: CharArray = originalSql.toCharArray(),
        val sqlToUse: StringBuilder = StringBuilder(originalSql),
        val namedParameters: MutableSet<String> = mutableSetOf(),
        val parameterList: MutableList<Parameter> = mutableListOf(),
        var totalParameterCount: Int = 0,
        var unnamedParameterCount: Int = 0,
        var escapes: Int = 0
    )

    /**
     * 参数信息
     * 
     * @property name 参数名称
     * @property startIndex 在 SQL 中的起始位置
     * @property endIndex 在 SQL 中的结束位置
     */
    private data class Parameter(val name: String, val startIndex: Int, val endIndex: Int)

    /**
     * 迭代方式解析 SQL 语句
     * 
     * 使用迭代而非递归，避免长 SQL 语句导致的栈溢出问题
     * 
     * @param context 解析上下文
     */
    private fun parseStatementIterative(context: ParseContext) {
        var position = 0
        
        while (position < context.statement.size) {
            // 跳过注释和引号内容
            val nextPos = sqlQuotedEnd(context.originalSql, position, context.dialect)
            if (nextPos != position) {
                position = nextPos
                continue
            }

            when (val char = context.statement[position]) {
                ':', '&' -> {
                    position = parseParameter(context, position, char)
                }
                '\\' -> {
                    position = if (handleEscapedColon(context, position)) {
                        position + 2
                    } else {
                        position + 1
                    }
                }
                '?' -> {
                    position = if (handleQuestionMark(context, position)) {
                        position + 2
                    } else {
                        context.unnamedParameterCount++
                        context.totalParameterCount++
                        position + 1
                    }
                }
                else -> position++
            }
        }
    }

    /**
     * 解析参数
     * 
     * 识别并解析命名参数，支持两种格式：
     * - 括号格式：`:{name}`
     * - 常规格式：`:name` 或 `:array[0].property`
     * 
     * @param context 解析上下文
     * @param start 参数起始位置
     * @param prefix 参数前缀字符（`:` 或 `&`）
     * @return 参数结束位置
     */
    private fun parseParameter(context: ParseContext, start: Int, prefix: Char): Int {
        val next = start + 1
        
        // 跳过 Postgres 的 :: 类型转换操作符
        if (prefix == ':' && next < context.statement.size && context.statement[next] == ':') {
            return start + 2
        }

        // A numeric slice delimiter in a[1:2] does not bind a JDBC value. Preserve
        // numeric names outside subscripts and ARRAY[:name] in dialect-free SQL.
        if (prefix == ':' && context.statement.getOrNull(next)?.isDigit() == true) {
            var lower = start - 1
            while (lower >= 0 && context.statement[lower].isDigit()) lower--
            if (lower >= 0 && context.statement[lower] == '[') return next
        }

        val (paramName, endPos) = when {
            prefix == ':' && next < context.statement.size && context.statement[next] == '{' ->
                parseBracketParameter(context, start, next)
            else ->
                parseRegularParameter(context, start, next)
        }

        if (paramName.isNotEmpty()) {
            context.namedParameters.add(paramName)
            context.parameterList.add(
                Parameter(paramName, start - context.escapes, endPos - context.escapes)
            )
            context.totalParameterCount++
        }

        return endPos
    }

    /**
     * 解析括号格式的参数
     * 
     * 格式：`:{paramName}`
     * 
     * @param context 解析上下文
     * @param start 参数起始位置
     * @param bracketStart 左括号位置
     * @return 参数名和结束位置
     * @throws InvalidParameterException 当括号未闭合或包含非法字符时
     */
    private fun parseBracketParameter(context: ParseContext, start: Int, bracketStart: Int): Pair<String, Int> {
        var pos = bracketStart + 1
        
        while (pos < context.statement.size && context.statement[pos] != '}') {
            val char = context.statement[pos]
            if (char == ':' || char == '{') {
                throw InvalidParameterException(
                    "Parameter name contains invalid character '$char' at position $start in statement: ${context.originalSql}"
                )
            }
            pos++
        }

        if (pos >= context.statement.size) {
            throw InvalidParameterException(
                "Non-terminated named parameter declaration at position $start in statement: ${context.originalSql}"
            )
        }

        val paramName = if (pos - bracketStart > 1) {
            context.originalSql.substring(bracketStart + 1, pos)
        } else ""

        return paramName to pos + 1
    }

    /**
     * 解析常规格式的参数
     * 
     * 支持简单参数和路径参数：
     * - 简单：`:name`
     * - 路径：`:user.name`、`:array[0]`、`:records[0].id`
     * 
     * @param context 解析上下文
     * @param start 参数起始位置
     * @param paramStart 参数名起始位置
     * @return 参数名和结束位置
     */
    private fun parseRegularParameter(context: ParseContext, start: Int, paramStart: Int): Pair<String, Int> {
        var pos = paramStart
        var hasSquareBracket = false

        while (pos < context.statement.size) {
            val char = context.statement[pos]
            
            when (char) {
                '[' -> hasSquareBracket = true
                ']' -> {
                    if (!hasSquareBracket) break
                    hasSquareBracket = false
                }
                else -> if (isParameterSeparator(char)) break
            }
            pos++
        }

        val paramName = if (pos - start > 1) {
            context.originalSql.substring(start + 1, pos)
        } else ""

        return paramName to pos
    }

    /**
     * 处理转义的冒号
     * 
     * 将 `\:` 转换为 `:`
     * 
     * @param context 解析上下文
     * @param position 当前位置
     * @return 是否处理了转义
     */
    private fun handleEscapedColon(context: ParseContext, position: Int): Boolean {
        val next = position + 1
        return if (next < context.statement.size && context.statement[next] == ':') {
            context.sqlToUse.deleteAt(position - context.escapes)
            context.escapes++
            true
        } else false
    }

    /**
     * 处理问号操作符
     * 
     * 识别 PostgreSQL 的特殊操作符：`??`、`?|`、`?&`
     * 
     * @param context 解析上下文
     * @param position 当前位置
     * @return 是否是特殊操作符
     */
    private fun handleQuestionMark(context: ParseContext, position: Int): Boolean {
        val next = position + 1
        if (next >= context.statement.size) return false
        val nextChar = context.statement[next]
        return nextChar == '?' || nextChar == '|' || nextChar == '&'
    }

    /**
     * 判断字符是否为参数分隔符
     * 
     * @param char 要判断的字符
     * @return 是否为分隔符
     */
    private fun isParameterSeparator(char: Char): Boolean =
        (char.code < SEPARATOR_INDEX_SIZE && separatorIndex[char.code]) || char.isWhitespace()

    /**
     * 替换命名参数为 JDBC 占位符
     * 
     * 将命名参数（如 `:name`）替换为 JDBC 占位符（`?`）。
     * 只有被 AST/任务标记为列表展开的参数出现位置会展开为多个占位符。
     * 
     * @param parsedSql 已解析的 SQL 对象
     * @param paramSource 参数值映射表，用于确定集合参数的展开数量
     * @return 替换后的 JDBC SQL 语句
     * 
     * Example:
     * ```kotlin
     * val parsed = parseSqlStatement(
     *     "SELECT * FROM users WHERE id IN (:ids)",
     *     mapOf("ids" to listOf(1, 2, 3)),
     *     listParameterOccurrences = setOf(0)
     * )
     * val sql = parsed.jdbcSql
     * // sql = "SELECT * FROM users WHERE id IN (?, ?, ?)"
     * ```
     */
    fun substituteNamedParameters(parsedSql: ParsedSql, paramSource: Map<String, Any?>? = null): String =
        renderNamedParameters(parsedSql, paramSource, recordWidth = false)

    /**
     * Collect the total placeholder count while rendering mixed scalar and list occurrences.
     * Record it only on a newly bound row. Public substitutions can supply an unrelated map
     * and must not mutate a cached statement or change future lazy bindings.
     */
    internal fun renderNamedParameters(
        parsedSql: ParsedSql,
        paramSource: Map<String, Any?>?,
        recordWidth: Boolean
    ): String {
        val names = parsedSql.bindingNames
        if (names.isEmpty()) return parsedSql.originalSql
        val simple = parsedSql.simpleNames
        val mixed = if (recordWidth) MixedExpansion(names.size) else null
        var count = names.size
        return buildString(parsedSql.originalSql.length) {
            var lastIndex = 0
            names.forEachIndexed { index, name ->
                val (start, end) = parsedSql.bindingIndexes[index]
                append(parsedSql.originalSql, lastIndex, start)
                // Leave scalar lookups lazy, including a binary value at an unmarked position.
                if (paramSource != null && index in parsedSql.listParameterOccurrences) {
                    val value = if (simple) paramSource[name] else getValueFromMap(paramSource, name)
                    val width = parsedSql.expansionValue(value).expansionWidth(name)
                    mixed?.widths?.set(index, width)
                    count += width - 1
                    append(listPlaceholders(width))
                } else {
                    append('?')
                }
                lastIndex = end
            }
            append(parsedSql.originalSql, lastIndex, parsedSql.originalSql.length)
            if (mixed != null) {
                parsedSql.mixedExpansion = mixed
                parsedSql.renderedSize = count
            }
        }
    }

    /** List expansion always uses the same JDBC separator, regardless of source dialect. */
    internal fun listPlaceholders(width: Int): String = if (width == 1) "?" else "?, ".repeat(width - 1) + "?"

    /**
     * SQL and typed-null hints only need a count. Do not copy a set or box each primitive
     * element just to compute it. A plain iterable has no size, so retain its snapshot only
     * in the current parsed row and consume it again only if the caller replaced the source.
     */
    internal fun singleListWidth(parsed: ParsedSql, source: Map<String, Any?>): Int? {
        if (parsed.bindingNames.size != 1 || 0 !in parsed.listParameterOccurrences) return null
        val name = parsed.bindingNames[0]
        val value = if (parsed.simpleNames) source[name] else getValueFromMap(source, name)
        return parsed.expansionValue(value).expansionWidth(name)
    }

    /** Preserve the scalar and null singleton interpretation of explicit raw list occurrences. */
    private fun Any?.expansionWidth(name: String): Int {
        val width = when (this) {
            is Collection<*> -> size
            is Array<*> -> size
            is IntArray -> size
            is LongArray -> size
            is ShortArray -> size
            is ByteArray -> size
            is CharArray -> size
            is DoubleArray -> size
            is FloatArray -> size
            is BooleanArray -> size
            is Iterable<*> -> count()
            else -> 1
        }
        if (width == 0) emptyListParameter(name)
        return width
    }

    /**
     * Preserve the collection iteration order, including sets. A fresh Array<Any?> keeps
     * JVM storage writable for heterogeneous values even when the source is a typed array.
     * A scalar (including null) at an explicitly marked occurrence represents one value.
     */
    private fun singleListValues(parsed: ParsedSql, source: Map<String, Any?>): Array<Any?> {
        val name = parsed.bindingNames[0]
        val input = if (parsed.simpleNames) source[name] else getValueFromMap(source, name)
        return expandedValues(name, parsed.expansionValue(input))
    }

    /** Copy to JDBC-owned storage only after checkout, including replacements made by hooks. */
    internal fun expandedValues(name: String, value: Any?): Array<Any?> {
        val values: Array<Any?> = when (value) {
            is Collection<*> -> value.toTypedArray<Any?>()
            is Array<*> -> arrayOfNulls<Any?>(value.size).also { value.copyInto(it) }
            is Iterable<*> -> value.toList().toTypedArray<Any?>()
            is CharArray -> Array<Any?>(value.size) { value[it] }
            is BooleanArray -> Array<Any?>(value.size) { value[it] }
            else -> numericArrayOrScalar(value)
        }
        if (values.isEmpty()) emptyListParameter(name)
        return values
    }

    /** Box primitive numbers at their original width. A scalar, including null, occupies one slot. */
    private fun numericArrayOrScalar(value: Any?): Array<Any?> = when (value) {
        is ByteArray -> Array<Any?>(value.size) { value[it] }
        is ShortArray -> Array<Any?>(value.size) { value[it] }
        is IntArray -> Array<Any?>(value.size) { value[it] }
        is LongArray -> Array<Any?>(value.size) { value[it] }
        is FloatArray -> Array<Any?>(value.size) { value[it] }
        is DoubleArray -> Array<Any?>(value.size) { value[it] }
        else -> arrayOf(value)
    }

    /**
     * Fill JDBC storage in one pass. The normal bound row has an exact capacity from SQL
     * expansion. A manual statement or a changed list may require a resize. Read and copy
     * each occurrence before requesting the next value because maps can have side effects.
     */
    private fun mixedValues(
        parsed: ParsedSql,
        source: Map<String, Any?>,
        rendered: MixedExpansion?
    ): Array<Any?> {
        val names = parsed.bindingNames
        val simple = parsed.simpleNames
        var result = arrayOfNulls<Any?>(maxOf(names.size, parsed.renderedSize))
        var offset = 0
        names.forEachIndexed { index, name ->
            val value = if (simple) source[name] else getValueFromMap(source, name)
            if (index !in parsed.listParameterOccurrences) {
                rendered?.observe(index, 0)
                result[offset++] = value
            } else {
                val snapshot = parsed.expansionValue(value)
                val elements = if (snapshot is Collection<*>) snapshot else snapshot.asListValue()
                val width = elements.size
                if (width == 0) emptyListParameter(name)
                // Reserve one slot per remaining occurrence even if all later values are scalars.
                val required = offset + width + names.size - index - 1
                if (required > result.size) result = result.copyOf(required)
                val start = offset
                for (element in elements) result[offset++] = element
                // Compare actual copied values, including repeated names, in this same pass.
                rendered?.observe(index, offset - start)
            }
        }
        return if (offset == result.size) result else result.copyOf(offset)
    }

    /**
     * 构建参数值数组
     * 
     * 将命名参数映射表转换为 JDBC 参数数组，只展开被 AST/任务标记的参数出现位置。
     * 
     * @param parsedSql 已解析的 SQL 对象
     * @param paramSource 参数值映射表
     * @return JDBC 参数数组
     * @throws InvalidDataAccessApiUsageException 当混用命名参数和 `?` 占位符时
     * 
     * Example:
     * ```kotlin
     * val parsed = parseSqlStatement("INSERT INTO users VALUES (:id, :name)")
     * val params = buildValueArray(parsed, mapOf("id" to 1, "name" to "John"))
     * // params = [1, "John"]
     * ```
     */
    fun buildValueArray(parsedSql: ParsedSql, paramSource: Map<String, Any?>): Array<Any?> =
        buildRowValues(parsedSql, paramSource, null)

    /**
     * Only the bound row's lazy array participates in execution validation. Standalone
     * conversions with another map must leave its original binding status untouched.
     */
    internal fun buildRowValues(
        parsedSql: ParsedSql,
        paramSource: Map<String, Any?>,
        rendered: MixedExpansion?
    ): Array<Any?> {
        validatePlaceholders(parsedSql)

        // The scalar shape has a known width. Fill the final JDBC array in occurrence order.
        if (parsedSql.listParameterOccurrences.isEmpty()) {
            val names = parsedSql.bindingNames
            if (parsedSql.simpleNames) {
                // An INSERT can identify its cached name order by reference.
                // Only the parser's frozen list is authoritative for positional reads.
                parsedSql.scalarNames?.let { return scalarValues(it, paramSource) }
                return Array(names.size) { paramSource[names[it]] }
            }
            return Array(names.size) { getValueFromMap(paramSource, names[it]) }
        }
        if (parsedSql.bindingNames.size == 1 && 0 in parsedSql.listParameterOccurrences) {
            return singleListValues(parsedSql, paramSource)
        }
        return mixedValues(parsedSql, paramSource, rendered)
    }

    /**
     * Align typed-null hints with the JDBC value array. Scalar rows share a frozen name list.
     * A manually constructed or edited statement needs its own snapshot at first access.
     * For expanded lists, repeat the name exactly once per generated placeholder.
     */
    fun buildParameterNameList(parsedSql: ParsedSql, paramSource: Map<String, Any?>): List<String> {
        validatePlaceholders(parsedSql)
        if (parsedSql.listParameterOccurrences.isEmpty()) {
            parsedSql.scalarNames?.let { return it }
        }
        singleListWidth(parsedSql, paramSource)?.let { width ->
            return parsedSql.singleListNames(width)
        }
        val simple = parsedSql.simpleNames
        return buildList(maxOf(parsedSql.renderedSize, parsedSql.bindingNames.size)) {
            parsedSql.bindingNames.forEachIndexed { index, paramName ->
                if (index in parsedSql.listParameterOccurrences) {
                    val value = if (simple) paramSource[paramName] else getValueFromMap(paramSource, paramName)
                    val width = parsedSql.expansionValue(value).expansionWidth(paramName)
                    repeat(width) { add(paramName) }
                } else {
                    add(paramName)
                }
            }
        }
    }

    /** Fail at the same boundary for an empty collection, array or expanded iterable. */
    private fun emptyListParameter(paramName: String): Nothing {
        throw InvalidDataAccessApiUsageException(
            "SQL list parameter occurrence '$paramName' must contain at least one value. " +
            "Handle empty lists before binding list parameters."
        )
    }

    /**
     * 验证占位符使用是否合法
     * 
     * 不允许在同一 SQL 中混用命名参数和 `?` 占位符
     * 
     * @param parsedSql 已解析的 SQL 对象
     * @throws InvalidDataAccessApiUsageException 当混用时抛出异常
     */
    private fun validatePlaceholders(parsedSql: ParsedSql) {
        if (parsedSql.namedParameterCount > 0 && parsedSql.unnamedParameterCount > 0) {
            throw InvalidDataAccessApiUsageException(
                "Not allowed to mix named and traditional ? placeholders. " +
                "You have ${parsedSql.namedParameterCount} named parameter(s) and " +
                "${parsedSql.unnamedParameterCount} traditional placeholder(s) in statement: ${parsedSql.originalSql}"
            )
        }
    }

    /**
     * 从映射表中获取值，支持路径表达式
     * 
     * 支持的路径格式：
     * - 简单：`name`
     * - 属性：`user.name`
     * - 索引：`array[0]`
     * - 复杂：`records[0].user.name`
     * 
     * @param map 参数映射表
     * @param path 参数路径
     * @return 参数值，如果路径无效则返回 null
     */
    private fun getValueFromMap(map: Map<String, Any?>, path: String): Any? {
        // 简单路径优化：如果没有特殊字符，直接从 map 取值
        if (!path.contains('[') && !path.contains('.')) {
            return map[path]
        }
        
        val keys = parsePath(path)
        return keys.fold(map as Any?) { current, key -> 
            navigateToValue(current, key)
        }
    }

    /**
     * 导航到指定键的值
     * 
     * 根据当前值的类型选择合适的访问方式
     * 
     * @param current 当前值
     * @param key 键或索引
     * @return 导航后的值
     */
    private fun navigateToValue(current: Any?, key: String): Any? = when (current) {
        null -> null
        is Map<*, *> -> current[key]
        is KPojo -> current.toDataMap()[key]
        is Iterable<*>, is Array<*>,
        is IntArray, is LongArray, is ShortArray, is ByteArray,
        is DoubleArray, is FloatArray, is BooleanArray -> 
            key.toIntOrNull()?.let { current.asListValue().getOrNull(it) }
        else -> null
    }

    /** 路径解析正则表达式（延迟初始化） */
    private val PATH_REGEX by lazy { """\.|(\[([0-9]+)])|(?<key>[^.\[\]]+)""".toRegex() }

    /**
     * 解析路径表达式
     * 
     * 将路径字符串解析为键列表
     * 
     * @param path 路径字符串，如 `array[0].property`
     * @return 键列表，如 `["array", "0", "property"]`
     */
    private fun parsePath(path: String): List<String> =
        PATH_REGEX.findAll(path)
            .mapNotNull { it.groups["key"]?.value ?: it.groups[2]?.value }
            .toList()

    /**
     * 将任意值转换为列表
     * 
     * 支持各种集合和数组类型的统一转换
     * 
     * @receiver 要转换的值
     * @return 转换后的列表
     */
    private fun Any?.asListValue(): List<Any?> = when (this) {
        null -> [null]
        is List<*> -> this
        is Iterable<*> -> this.toList()
        is Array<*> -> this.asList()
        is IntArray -> this.asList()
        is LongArray -> this.asList()
        is ShortArray -> this.asList()
        is ByteArray -> this.asList()
        is CharArray -> this.asList()
        is DoubleArray -> this.asList()
        is FloatArray -> this.asList()
        is BooleanArray -> this.asList()
        else -> [this]
    }
}
