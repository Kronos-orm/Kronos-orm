/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.SqlNode
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.inspect.SqlNodeWalker
import com.kotlinorm.syntax.token.SqlUnsafeToken
import com.kotlinorm.syntax.validate.SqlDialectValidator
import com.kotlinorm.syntax.validate.SqlValidationSeverity

data class RenderedSql(
    val sql: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val parameterNames: List<String> = parameters.keys.toList(),
    val listParameterOccurrences: Set<Int> = emptySet(),
    val slotOccurrences: List<RenderedSqlSlotOccurrence> = emptyList(),
    /** True when [parameterNames] is the complete final SQL occurrence order. */
    val parameterLayoutComplete: Boolean = false
) {
    val orderedParameters: List<Any?>
        get() = parameterNames.map { parameters[it] }
}

/** A rendered placeholder linked to its immutable AST slot and occurrence within that slot. */
data class RenderedSqlSlotOccurrence(
    val parameterName: String,
    val slotRef: SqlParameter.SlotRef,
    val occurrenceIndex: Int
)

/**
 * One collector owns the final layout for one render. Ordinary names are inserted into
 * the output map in encounter order. Read their values only once SQL generation finishes,
 * so callbacks on caller-supplied maps cannot mutate the tree during rendering.
 */
internal class SqlRenderParameterCollector(private val dialect: SqlDialect) {
    private val names = ArrayList<String>(4)
    private var ordinary: LinkedHashMap<String, Any?>? = null
    private var expansions: MutableSet<Int>? = null
    private var slots: MutableList<RenderedSqlSlotOccurrence>? = null
    private var counts: MutableMap<SqlParameter.SlotRef, Int>? = null
    private var userSlotPositions: MutableSet<Int>? = null
    private var containsRawSql = false
    val size: Int get() = names.size

    private class RepeatedOperand(val reference: SqlParameter.SlotRef, var name: String? = null)
    private var repeatedOperands: MutableList<RepeatedOperand>? = null

    /**
     * A dialect can expand one source argument into several AST positions. Give each source
     * use a private reference so expanding it replays that occurrence, while two arguments
     * containing the very same cached node still obtain separate bindings. A nested expansion
     * inherits any identity already established by its parent.
     */
    fun repeatableOperand(source: SqlExpr): SqlExpr {
        if (source is SqlExpr.Column || source is SqlExpr.StringLiteral || source is SqlExpr.NumberLiteral) return source
        return object : SqlNodeRewriter {
            override fun rewriteExpr(expr: SqlExpr): SqlExpr {
                val parameter = expr as? SqlExpr.Parameter ?: return super.rewriteExpr(expr)
                val slot = parameter.parameter as? SqlParameter.SlotRef ?: return expr
                val repeated = repeatedOperands ?: mutableListOf<RepeatedOperand>().also { repeatedOperands = it }
                // Identity is local to this render. Structural equality still keys the binding map.
                if (repeated.any { it.reference === slot }) return expr
                val detached = slot.copy()
                repeated.add(RepeatedOperand(detached))
                return parameter.copy(parameter = detached)
            }
        }.rewriteExpr(source)
    }

    /** Record raw names at their actual position, including repetitions of a structured name. */
    fun recordRaw(fragment: String) {
        containsRawSql = true
        SqlRenderedParameterScanner.visit(fragment, dialect) { name, _, _ -> recordName(name) }
    }

    /** Repeat lexical positions without allocating a second binding for a dialect replay. */
    fun repeatFrom(start: Int) {
        for (index in start until names.size) {
            if (expansions?.contains(index) == true) expansions?.add(names.size)
            if (userSlotPositions?.contains(index) == true) userSlotPositions?.add(names.size)
            names.add(names[index])
        }
    }

    /** Positional placeholders do not advance the indexes used by JDBC list expansion. */
    fun renderParameter(parameter: SqlParameter, expandAsList: Boolean): String =
        if (parameter is SqlParameter.Positional) "?" else ":${record(parameter, expandAsList)}"

    /** The custom renderer also uses this path after it recovers placeholders from SQL. */
    fun record(parameter: SqlParameter, expandAsList: Boolean): String {
        if (expandAsList) {
            val indexes = expansions ?: mutableSetOf<Int>().also { expansions = it }
            indexes.add(names.size)
        }
        return when (parameter) {
            is SqlParameter.Named -> recordName(parameter.name)
            is SqlParameter.SlotRef -> recordSlot(parameter).also { names.add(it) }
            is SqlParameter.Positional -> error("Positional parameters have no name")
        }
    }

    /** Only user names in the generated namespace need positions for a possible collision. */
    private fun recordName(name: String): String {
        val bindings = ordinary ?: LinkedHashMap<String, Any?>(4).also { ordinary = it }
        bindings[name] = null
        if (name.startsWith(BOUND_PREFIX)) {
            val positions = userSlotPositions ?: mutableSetOf<Int>().also { userSlotPositions = it }
            positions.add(names.size)
        }
        names.add(name)
        return name
    }

    /**
     * A single compiled comparison needs no count map. Allocate one only when another
     * distinct source occurrence appears, seeding it with the first occurrence.
     */
    private fun recordSlot(slot: SqlParameter.SlotRef): String {
        val operand = repeatedOperands?.firstOrNull { it.reference === slot }
        operand?.name?.let { return it }
        val bindings = slots ?: ArrayList<RenderedSqlSlotOccurrence>(2).also { slots = it }
        val index = if (bindings.isEmpty()) 0 else {
            val next = counts ?: mutableMapOf(bindings.first().slotRef to 1).also { counts = it }
            val count = next[slot] ?: 0
            next[slot] = count + 1
            count
        }
        val name = slot.renderedBoundName(index)
        bindings.add(RenderedSqlSlotOccurrence(name, slot, index))
        operand?.name = name
        return name
    }

    /**
     * Transfer the layout directly to the result. An untracked renderer prints base names
     * and needs a rewrite. Tracked renderers only rewrite when a user reserved a slot name.
     */
    fun finish(sql: String, context: SqlRenderContext, tracked: Boolean = true): RenderedSql {
        val bindings = slots
        var output = sql
        if (bindings != null) {
            val renamed = resolveCollisions(bindings, context.parameterValues)
            if (!tracked || renamed) output = rewritePlaceholders(sql, names, dialect)
        }
        val values = ordinary
        if (values != null) {
            // Strict validation must report every missing key before reading even one value.
            if (context.strictParameterBinding) {
                val missing = values.keys.filterNot { it in context.parameterValues }
                if (missing.isNotEmpty()) throw UnboundSqlParameterException(missing)
            }
            for (entry in values.entries) entry.setValue(context.parameterValues[entry.key])
        }
        return RenderedSql(output, values.orEmpty(), names, expansions.orEmpty(), bindings.orEmpty(), tracked && !containsRawSql)
    }

    /**
     * A user name may appear after its colliding slot. Reserve all ordinary names first,
     * then update slot positions and their dialect replays together. The length-prefixed
     * generated names cannot collide with each other's suffixed variants.
     */
    private fun resolveCollisions(
        bindings: MutableList<RenderedSqlSlotOccurrence>,
        values: Map<String, Any?>
    ): Boolean {
        if (userSlotPositions == null && values.isEmpty()) return false
        var changed = false
        for (i in bindings.indices) {
            val slot = bindings[i]
            val original = slot.parameterName
            if (original !in values && ordinary?.containsKey(original) != true) continue
            var suffix = 1
            var replacement = "${original}_$suffix"
            while (replacement in values || ordinary?.containsKey(replacement) == true) {
                replacement = "${original}_${++suffix}"
            }
            for (position in names.indices) {
                if (names[position] == original && userSlotPositions?.contains(position) != true) {
                    names[position] = replacement
                }
            }
            bindings[i] = slot.copy(parameterName = replacement)
            changed = true
        }
        return changed
    }
}

data class SqlRenderContext(
    val dialect: SqlDialect = SqlDialect.Standard,
    val parameterValues: Map<String, Any?> = emptyMap(),
    val strictParameterBinding: Boolean = false,
    val lowerer: SqlDialectLowerer = SqlDialectLowerer.None,
    @ExperimentalKronosSyntaxApi
    val planner: SqlDialectPlanner = SqlDialectPlanner.None,
    val validator: SqlDialectValidator = SqlDialectValidator.None,
    val validateBeforeRender: Boolean = true
) {
    fun bind(name: String, value: Any?): SqlRenderContext =
        copy(parameterValues = parameterValues + (name to value))

    fun bindAll(values: Map<String, Any?>): SqlRenderContext =
        copy(parameterValues = parameterValues + values)
}

class UnboundSqlParameterException(
    val parameterNames: List<String>
) : IllegalArgumentException("Unbound SQL parameter(s): ${parameterNames.joinToString(", ")}")

/**
 * A renderer without event tracking emits base placeholder names. Recover repeated slots
 * from their lexical occurrences, preserving occurrence-specific list expansion. Reject
 * ambiguous raw aliases because guessing which instance is a slot can silently swap values.
 */
internal fun renderedSql(sql: String, context: SqlRenderContext, node: SqlNode): RenderedSql {
    val byName = mutableMapOf<String, ArrayDeque<SqlExpr.Parameter>>()
    val ordinaryNames = mutableSetOf<String>()
    val slotNames = mutableSetOf<String>()

    // A raw occurrence is scalar even if a later AST node with the same name expands.
    fun recordRawNames(text: String) {
        SqlRenderedParameterScanner.visit(text, context.dialect) { name, _, _ ->
            ordinaryNames += name
            byName.getOrPut(name) { ArrayDeque() }.addLast(SqlExpr.Parameter(SqlParameter.Named(name)))
        }
    }
    SqlNodeWalker.walk(node) { current ->
        when (current) {
            is SqlExpr.Parameter -> {
                val name = when (val parameter = current.parameter) {
                    is SqlParameter.Named -> parameter.name.also { ordinaryNames += it }
                    is SqlParameter.SlotRef -> parameter.renderedBaseName().also { slotNames += it }
                    is SqlParameter.Positional -> return@walk
                }
                byName.getOrPut(name) { ArrayDeque() }.addLast(current)
            }
            is SqlExpr.UnsafeRaw -> recordRawNames(current.sql)
            is SqlUnsafeToken.Text -> recordRawNames(current.value)
            else -> Unit
        }
    }
    require(slotNames.none { it in ordinaryNames }) { "Ambiguous compiled SQL slot placeholder" }
    val collector = SqlRenderParameterCollector(context.dialect)
    SqlRenderedParameterScanner.visit(sql, context.dialect) { name, _, _ ->
        val source = byName[name]?.removeFirstOrNull()
        require(source != null || name !in slotNames) { "Custom renderer repeated an untracked SQL slot" }
        collector.record(source?.parameter ?: SqlParameter.Named(name), source?.expandAsList == true)
    }
    return collector.finish(sql, context, tracked = false)
}

private const val BOUND_PREFIX = "__kronos_bound_"

/** Internal named-placeholder spelling emitted by the SQL renderer for a reusable AST slot. */
internal fun SqlParameter.SlotRef.renderedBaseName(): String =
    "__kronos_slot_${callSiteId.length}_${callSiteId}_${slotId}"

/** Produce the distinct placeholder name for one occurrence of a reusable syntax slot. */
internal fun SqlParameter.SlotRef.renderedBoundName(occurrenceIndex: Int): String =
    "$BOUND_PREFIX${callSiteId.length}_${callSiteId}_${slotId}_$occurrenceIndex"

/** Rewrite only exact token ranges. Quoted text, comments and ordinary names stay intact. */
private fun rewritePlaceholders(sql: String, names: List<String>, dialect: SqlDialect): String {
    return buildString(sql.length) {
        var copiedThrough = 0
        var position = 0
        SqlRenderedParameterScanner.visit(sql, dialect) { name, start, end ->
            val replacement = checkNotNull(names.getOrNull(position++)) { "Unexpected named parameter" }
            if (replacement != name) {
                check(replacement.startsWith(BOUND_PREFIX)) { "Cannot rewrite a non-slot SQL parameter" }
                append(sql, copiedThrough, start)
                append(':')
                append(replacement)
                copiedThrough = end
            }
        }
        check(position == names.size) { "Renderer and scanner disagree about named parameter count" }
        append(sql, copiedThrough, sql.length)
    }
}

internal fun throwOnDialectErrors(context: SqlRenderContext, diagnostics: List<com.kotlinorm.syntax.validate.SqlValidationDiagnostic>) {
    if (!context.validateBeforeRender || diagnostics.isEmpty()) return
    val errors = diagnostics.filter { it.severity == SqlValidationSeverity.Error }
    if (errors.isNotEmpty()) {
        throw com.kotlinorm.syntax.validate.SqlValidationException(errors)
    }
}

internal object SqlRenderedParameterScanner {
    /** Use the same token rules for binding, collision resolution and raw fragments. */
    fun collectNamedParameters(sql: String): List<String> = buildList {
        visit(sql) { name, _, _ -> add(name) }
    }

    /**
     * Capture parameter ranges outside literals and comments. Match Core's named-parameter
     * grammar, including numeric suffixes such as id@1, casts, escaped colons and braced names.
     * Positional '?' placeholders never consume a named parameter index.
     */
    fun visit(sql: String, dialect: SqlDialect = SqlDialect.Standard, consume: (String, Int, Int) -> Unit) {
        if (':' !in sql && '&' !in sql) return
        var index = 0
        while (index < sql.length) {
            val next = sql.getOrNull(index + 1)
            val char = sql[index]
            val quoted = sqlQuotedEnd(sql, index, dialect)
            when {
                quoted > index -> index = quoted
                (char == ':' || char == '\\') && next == ':' -> index += 2
                char == ':' && next == '{' -> {
                    val end = sql.indexOf('}', index + 2)
                    require(end >= 0) { "Unclosed SQL parameter at offset $index" }
                    if (end > index + 2) consume(sql.substring(index + 2, end), index, end + 1)
                    index = end + 1
                }
                // Array slices such as a[1:2] and a[2:] do not introduce a binding.
                (char == ':' || char == '&') && (next == '_' || next?.isLetter() == true) -> {
                    val end = parameterEnd(sql, index + 1)
                    if (end > index + 1) consume(sql.substring(index + 1, end), index, end)
                    index = end
                }
                else -> index++
            }
        }
    }

    /** Preserve indexed names like ids[0] while leaving an enclosing SQL array bracket intact. */
    private fun parameterEnd(sql: String, start: Int): Int {
        var index = start
        var bracket = false
        while (index < sql.length) {
            when (val char = sql[index]) {
                '[' -> bracket = true
                ']' -> if (bracket) bracket = false else break
                else -> if (char.isWhitespace() || char in "\"':&,;()|=+-*%/\\<>^") break
            }
            index++
        }
        return index
    }
}

/**
 * Skip a quoted token or comment while scanning named parameters. Return the exclusive end or [start]
 * if the character does not open either. Pass the renderer dialect whenever it is known.
 * Dialect-free JDBC text can contain either dollar literals or bracketed identifiers.
 */
public fun sqlQuotedEnd(sql: String, start: Int, dialect: SqlDialect? = null): Int {
    val char = sql.getOrNull(start) ?: return start
    return when (char) {
        '-' -> if (sql.getOrNull(start + 1) == '-') lineCommentEnd(sql, start) else start
        '#' -> if (dialect?.family == SqlDialectFamily.MySql) lineCommentEnd(sql, start) else start
        '/' -> if (sql.getOrNull(start + 1) == '*') blockCommentEnd(sql, start, dialect) else start
        '\'', '"', '`' -> {
            // PostgreSQL E'...' permits escapes even when plain strings are standard-conforming.
            val escapeString = char == '\'' && dialect?.family == SqlDialectFamily.PostgreSql &&
                sql.getOrNull(start - 1)?.uppercaseChar() == 'E' &&
                sql.getOrNull(start - 2)?.isLetterOrDigit() != true && sql.getOrNull(start - 2) != '_'
            quotedEnd(sql, start, char, dialect?.standardEscapeStrings == false || escapeString)
        }
        '$' -> if (dialect == null || dialect.family == SqlDialectFamily.PostgreSql) {
            dollarQuotedEnd(sql, start)
        } else start
        '[' -> when {
            dialect?.family == SqlDialectFamily.SqlServer -> quotedEnd(sql, start, ']', false)
            // Keep array indexes such as ids[:id] and ARRAY[:id] visible to the binder.
            dialect == null && !isArraySubscript(sql, start) -> quotedEnd(sql, start, ']', false)
            else -> start
        }
        else -> start
    }
}

/** End a line comment on LF, CRLF or a bare carriage return. */
private fun lineCommentEnd(sql: String, start: Int): Int {
    var index = start + 1
    while (index < sql.length && sql[index] != '\n' && sql[index] != '\r') index++
    return index
}

/** PostgreSQL and SQL Server both allow nested block comments. */
private fun blockCommentEnd(sql: String, start: Int, dialect: SqlDialect?): Int {
    val nested = dialect?.family == SqlDialectFamily.PostgreSql || dialect?.family == SqlDialectFamily.SqlServer
    var depth = 1
    var index = start + 2
    while (index + 1 < sql.length) {
        // Consume both delimiters together so overlapping pairs cannot close the wrong block.
        when {
            sql[index] == '*' && sql[index + 1] == '/' -> {
                index += 2
                if (--depth == 0) return index
            }
            nested && sql[index] == '/' && sql[index + 1] == '*' -> {
                depth++
                index += 2
            }
            else -> index++
        }
    }
    return sql.length
}

/** Distinguish an attached subscript from an identifier when no SQL dialect is available. */
private fun isArraySubscript(sql: String, start: Int): Boolean {
    val previous = sql.getOrNull(start - 1)
    return previous?.isLetterOrDigit() == true || previous == '_' || previous == ']' ||
        previous == ')' || previous == '"' || sql.getOrNull(start + 1) == ':'
}

/** Doubled closing delimiters escape a quote, including the SQL Server closing bracket. */
private fun quotedEnd(sql: String, start: Int, close: Char, backslashEscapes: Boolean): Int {
    var index = start + 1
    while (index < sql.length) {
        when {
            backslashEscapes && sql[index] == '\\' -> index += 2
            sql[index] != close -> index++
            sql.getOrNull(index + 1) == close -> index += 2
            else -> return index + 1
        }
    }
    return sql.length
}

/** PostgreSQL allows both dollar pairs and tagged delimiters around arbitrary literal text. */
private fun dollarQuotedEnd(sql: String, start: Int): Int {
    val prior = sql.getOrNull(start - 1)
    if (prior == '_' || prior?.isLetterOrDigit() == true) return start
    var cursor = start + 1
    if (sql.getOrNull(cursor)?.isDigit() == true) return start
    while (cursor < sql.length && (sql[cursor] == '_' || sql[cursor].isLetterOrDigit())) cursor++
    if (sql.getOrNull(cursor) != '$') return start
    val marker = sql.substring(start, cursor + 1)
    val end = sql.indexOf(marker, cursor + 1)
    return if (end < 0) sql.length else end + marker.length
}
