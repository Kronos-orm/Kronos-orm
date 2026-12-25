/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.database

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.IndexedParameters
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.utils.fieldForParameter
import com.kotlinorm.utils.toDatabaseParameterValue
import com.kotlinorm.utils.convertDatabaseValue

internal fun SqlStatement.renderForCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    fieldsMap: Map<String, Field> = emptyMap(),
    slotBindings: SqlSlotBindings? = null
): RenderedSql = renderCore(dataSource, parameterValues, fieldsMap, parametersArePrepared = false, slotBindings = slotBindings)

internal fun SqlStatement.renderPreparedForCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    slotBindings: SqlSlotBindings? = null
): RenderedSql {
    // Prepared slot values are carried separately so the syntax renderer does not treat
    // their generated names as user parameters and unnecessarily rename each occurrence.
    val slotNames = slotBindings?.preparedParameterNames().orEmpty()
    val ordinaryParameters = if (slotNames.isEmpty()) parameterValues else parameterValues.filterKeys { it !in slotNames }
    return renderCore(
        dataSource,
        ordinaryParameters,
        emptyMap(),
        parametersArePrepared = true,
        slotBindings = slotBindings
    )
}

/**
 * Keep only parameters actually emitted by the dialect. The lexical cache retains both
 * occurrence order and membership so repeated renders need no parsed row or per-call set.
 * Already prepared values must bypass conversion, including list element conversion.
 */
private fun SqlStatement.renderCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    fieldsMap: Map<String, Field>,
    parametersArePrepared: Boolean,
    slotBindings: SqlSlotBindings? = null
): RenderedSql {
    val dialect = dataSource.sqlDialect
    val base = renderWithDefaultContext(dialect, parameterValues)
    slotBindings?.validateOccurrences(base.slotOccurrences, uniqueLayout = base.parameterNames is WriteParameterOrder)
    // Only opaque SQL needs a lexical scan. Structured syntax already supplies the
    // final names, including repeated occurrences introduced by a dialect.
    val layout = if (base.parameterLayoutComplete) null else NamedParameterUtils.dialectLayout(base.sql, dialect)
    val scanned = if (base.parameterLayoutComplete) null else layout?.lexicalParameters
        ?: NamedParameterUtils.parameterNames(base.sql)
    val ordered = scanned?.ordered ?: base.parameterNames
    val slots = base.slotOccurrences
    // A lexical disagreement can shift every later list index. Reject it before
    // conversion rather than dropping a slot or expanding the wrong parameter.
    if (scanned != null && (slots.isNotEmpty() || base.listParameterOccurrences.isNotEmpty())) {
        check(ordered == base.parameterNames) { "SQL renderer and JDBC parser disagree on parameter order." }
    }
    val ordinary = base.parameters
    if (slots.isEmpty() && scanned == null && (parametersArePrepared || ordinary.isEmpty())) return base

    // A cached scalar write has already proved the exact occurrence order. Bind
    // fresh values directly into the row used by JDBC. Never reuse a previous row.
    if (ordered is WriteParameterOrder && slotBindings != null) {
        val row = Array<Any?>(slots.size) { index ->
            val occurrence = slots[index]
            val binding = slotBindings.binding(occurrence.slotRef, occurrence.occurrenceIndex)
            if (parametersArePrepared) binding.value
            else binding.convertParameter(dataSource, fieldsMap, occurrence.parameterName, expand = false)
        }
        return base.copy(parameters = IndexedParameters(ordered, row))
    }

    // The renderer has read all caller-owned inputs. Reuse its private snapshot when
    // possible and write slot values directly into the same result in binding order.
    val values: LinkedHashMap<String, Any?> = if (ordinary is LinkedHashMap && ordinary !== parameterValues) ordinary
        else LinkedHashMap<String, Any?>(ordinary.size + slots.size).apply { putAll(ordinary) }
    if (scanned != null) values.keys.retainAll(scanned.used)
    val expanded = if (base.listParameterOccurrences.isEmpty() || parametersArePrepared) emptySet()
        else base.listParameterOccurrences.mapNotNullTo(mutableSetOf()) { ordered.getOrNull(it) }
    if (!parametersArePrepared) {
        for (entry in values.entries) {
            entry.setValue(toDatabaseParameterValue(
                dataSource, fieldsMap, entry.key, entry.value, expandAsList = entry.key in expanded
            ))
        }
    }

    // Consume the slot descriptor once. It supplies the field and source types without
    // constructing a second parameter map or a one-entry field map per placeholder.
    for (occurrence in slots) {
        val source = checkNotNull(slotBindings) {
            "Rendered SQL contains compiled slots without execution-local bindings."
        }
        val slot = source.binding(occurrence.slotRef, occurrence.occurrenceIndex)
        val key = occurrence.parameterName
        if (key in values) {
            check(parametersArePrepared && values[key] === slot.value) {
                "Compiled SQL slot collides with an ordinary or changed parameter."
            }
            continue
        }
        values[key] = if (parametersArePrepared) slot.value
            else slot.convertParameter(dataSource, fieldsMap, key, key in expanded)
    }
    val names = if (scanned == null || values.size == scanned.used.size) ordered else ordered.filter { it in values }
    if (layout != null) {
        return base.copy(parameters = NamedParameterUtils.DialectBindings(base.sql, layout, values), parameterNames = names)
    }
    return if (values === ordinary && names === base.parameterNames) base
        else base.copy(parameters = values, parameterNames = names)
}

/** Scalar and expanding parameters share source metadata, field lookup and codec selection. */
private fun SqlSlotBinding.convertParameter(
    dataSource: KronosDataSourceWrapper,
    fieldsMap: Map<String, Field>,
    key: String,
    expand: Boolean
): Any? = convertDatabaseValue(
    dataSource, field ?: fieldsMap.fieldForParameter(key), key, value,
    expand, null, sourceType, sourceTypeInfo, elementSourceType, elementSourceTypeInfo
)
