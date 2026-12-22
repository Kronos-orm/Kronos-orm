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
import com.kotlinorm.syntax.inspect.SqlNodeWalker
import com.kotlinorm.syntax.validate.SqlDialectValidator
import com.kotlinorm.syntax.validate.SqlValidationSeverity

data class RenderedSql(
    val sql: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val parameterNames: List<String> = parameters.keys.toList(),
    val listParameterOccurrences: Set<Int> = emptySet()
) {
    val orderedParameters: List<Any?>
        get() = parameterNames.map { parameters[it] }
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
 * Collect named occurrences and list positions during the same AST walk. Positional
 * placeholders do not participate in list indexing. Raw fragments can add names unseen
 * by the AST, so the rendered SQL remains part of the binding contract.
 */
internal fun renderedSql(sql: String, context: SqlRenderContext, node: SqlNode): RenderedSql {
    val names = mutableListOf<String>()
    val expansions = buildSet<Int> {
        SqlNodeWalker.walk(node) { visited ->
            val parameter = visited as? SqlExpr.Parameter ?: return@walk
            val named = parameter.parameter as? SqlParameter.Named ?: return@walk
            if (parameter.expandAsList) add(names.size)
            names.add(named.name)
        }
    }
    supplementNames(names, SqlRenderedParameterScanner.collectNamedParameters(sql))
    return RenderedSql(sql, context.bindOccurrences(names), names, expansions)
}

/**
 * Ordinary statements render each named parameter in AST order. Only build counts when
 * dialect rewriting or raw SQL changes that sequence. Repeated extra occurrences remain
 * at the end in lexical order, preserving the original compatibility rule.
 */
private fun supplementNames(names: MutableList<String>, rendered: List<String>) {
    if (names == rendered || rendered.isEmpty()) return
    val remaining = mutableMapOf<String, Int>()
    for (name in names) remaining[name] = (remaining[name] ?: 0) + 1
    for (name in rendered) {
        val count = remaining[name] ?: 0
        if (count > 0) remaining[name] = count - 1 else names.add(name)
    }
}

/**
 * Validate all missing keys before reading any values in strict mode. A null value with
 * an existing key is bound. Resolve each distinct name once in first-appearance order.
 */
private fun SqlRenderContext.bindOccurrences(names: List<String>): Map<String, Any?> {
    if (names.isEmpty()) return emptyMap()
    if (strictParameterBinding) {
        val distinct = names.toSet()
        val missing = distinct.filterNot { it in parameterValues }
        if (missing.isNotEmpty()) throw UnboundSqlParameterException(missing)
        return distinct.associateWith { parameterValues[it] }
    }
    val values = LinkedHashMap<String, Any?>(names.size)
    for (name in names) {
        if (!values.containsKey(name)) values[name] = parameterValues[name]
    }
    return values
}

internal fun throwOnDialectErrors(context: SqlRenderContext, diagnostics: List<com.kotlinorm.syntax.validate.SqlValidationDiagnostic>) {
    if (!context.validateBeforeRender || diagnostics.isEmpty()) return
    val errors = diagnostics.filter { it.severity == SqlValidationSeverity.Error }
    if (errors.isNotEmpty()) {
        throw com.kotlinorm.syntax.validate.SqlValidationException(errors)
    }
}

internal object SqlRenderedParameterScanner {
    /**
     * Scan for placeholders outside quoted literals and identifiers, including those
     * emitted by raw SQL. Statements without a colon need no scanner state or output list.
     */
    fun collectNamedParameters(sql: String): List<String> {
        if (':' !in sql) return emptyList()
        val names = mutableListOf<String>()
        var index = 0
        var inSingleQuote = false
        var inDoubleQuote = false
        while (index < sql.length) {
            val char = sql[index]
            when {
                char == '\'' && !inDoubleQuote -> {
                    inSingleQuote = !inSingleQuote
                    index++
                }
                char == '"' && !inSingleQuote -> {
                    inDoubleQuote = !inDoubleQuote
                    index++
                }
                char == ':' && !inSingleQuote && !inDoubleQuote && index + 1 < sql.length && sql[index + 1] != ':' -> {
                    val start = index + 1
                    var end = start
                    while (end < sql.length && isParameterNameChar(sql[end])) end++
                    if (end > start && isParameterNameStart(sql[start])) {
                        names += sql.substring(start, end)
                        index = end
                    } else {
                        index++
                    }
                }
                else -> index++
            }
        }
        return names
    }

    private fun isParameterNameStart(char: Char): Boolean =
        char == '_' || char.isLetter()

    private fun isParameterNameChar(char: Char): Boolean =
        char == '_' || char.isLetterOrDigit()
}
