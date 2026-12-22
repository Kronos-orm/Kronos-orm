/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.database

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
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
    val rendered = toRenderedSql(
        SqlRenderContext(
            dialect = dataSource.sqlDialect,
            parameterValues = parameterValues
        )
    )
    val names = NamedParameterUtils.parameterNames(rendered.sql)
    val parameters = rendered.parameters.filterKeys { it in names.used }
    val bound = if (parametersArePrepared) parameters else {
        // Only explicitly marked occurrences participate in list expansion.
        val listNames: Set<String> = if (rendered.listParameterOccurrences.isEmpty()) emptySet() else {
            rendered.listParameterOccurrences.mapNotNullTo(mutableSetOf()) { names.ordered.getOrNull(it) }
        }
        parameters.mapValues { (key, value) ->
            toDatabaseParameterValue(dataSource, fieldsMap, key, value, expandAsList = key in listNames)
        }
    }
    return rendered.copy(
        parameters = bound,
        parameterNames = if (bound.size == names.used.size) names.ordered else names.ordered.filter { it in bound }
    )
}
