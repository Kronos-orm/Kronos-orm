/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.database

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.parser.SqlParameterNames
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.utils.toDatabaseParameterValue

internal fun SqlStatement.renderForCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    fieldsMap: Map<String, Field> = emptyMap()
): RenderedSql = renderCore(dataSource, parameterValues, fieldsMap, parametersArePrepared = false)

internal fun SqlStatement.renderPreparedForCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>
): RenderedSql = renderCore(dataSource, parameterValues, emptyMap(), parametersArePrepared = true)

/**
 * Keep only parameters actually emitted by the dialect. The lexical cache retains both
 * occurrence order and membership so repeated renders need no parsed row or per-call set.
 * Already prepared values must bypass conversion, including list element conversion.
 */
private fun SqlStatement.renderCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    fieldsMap: Map<String, Field>,
    parametersArePrepared: Boolean
): RenderedSql {
    val rendered = renderWithDefaultContext(dataSource.sqlDialect, parameterValues)
    val names = NamedParameterUtils.parameterNames(rendered.sql)
    // Syntax has already bound each distinct name. Reuse the result if Core agrees on lexical order.
    if (names.ordered == rendered.parameterNames) {
        if (parametersArePrepared || rendered.parameters.isEmpty()) return rendered
        // Both bindOccurrences and SelectSqlTemplate.bind allocate a private map per render.
        // With identical names every key survives filtering. Convert after all reads so a
        // codec cannot change the input of a later binding through a caller-owned map.
        val bindings = rendered.parameters
        if (bindings !== parameterValues && bindings is LinkedHashMap && rendered.listParameterOccurrences.isEmpty()) {
            for (entry in bindings.entries) {
                entry.setValue(toDatabaseParameterValue(dataSource, fieldsMap, entry.key, entry.value))
            }
            return rendered
        }
    }
    val bound = if (parametersArePrepared) {
        rendered.parameters.filterKeys { it in names.used }
    } else {
        rendered.convertParameters(dataSource, fieldsMap, names)
    }
    return rendered.copy(
        parameters = bound,
        parameterNames = if (bound.size == names.used.size) names.ordered else names.ordered.filter { it in bound }
    )
}

/**
 * Filter and convert in the original map order without constructing a separate filtered map.
 * List expansion is occurrence based. Associate the indicated positions with lexical names
 * once so repeated scalar occurrences of a list parameter retain the same converted value.
 */
private fun RenderedSql.convertParameters(
    dataSource: KronosDataSourceWrapper,
    fieldsMap: Map<String, Field>,
    names: SqlParameterNames
): Map<String, Any?> {
    val listNames: Set<String> = if (listParameterOccurrences.isEmpty()) emptySet() else {
        listParameterOccurrences.mapNotNullTo(mutableSetOf()) { names.ordered.getOrNull(it) }
    }
    val converted = LinkedHashMap<String, Any?>(names.used.size)
    for ((key, value) in parameters) {
        if (key in names.used) {
            converted[key] = toDatabaseParameterValue(dataSource, fieldsMap, key, value, expandAsList = key in listNames)
        }
    }
    return converted
}
