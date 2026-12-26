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
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.utils.convertDatabaseValue
import com.kotlinorm.utils.fieldForParameter
import com.kotlinorm.utils.toDatabaseParameterValue

/**
 * Re-render an atomic task with already encoded values. Slot names are generated
 * by syntax and must not reserve themselves as ordinary user parameters. Hooks can
 * add or replace entries, so verify the current keys before skipping the filter.
 */
internal fun SqlStatement.renderPreparedForCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    slotBindings: SqlSlotBindings? = null
): RenderedSql {
    val slotNames = slotBindings?.preparedParameterNames().orEmpty()
    val ordinaryParameters = when {
        slotNames.isEmpty() -> parameterValues
        // A live entries view would force an otherwise array-backed row into a map.
        parameterValues is IndexedParameters<*> && parameterValues.size == slotNames.size &&
            slotNames.all { parameterValues.containsKey(it) } -> emptyMap()
        else -> parameterValues.filterKeys { it !in slotNames }
    }
    return renderForCore(
        dataSource,
        ordinaryParameters,
        emptyMap(),
        parametersArePrepared = true,
        slotBindings = slotBindings
    )
}

/**
 * Match the rendered statement against the current execution before invoking any Codec.
 * A complete parameter-free statement or a proven scalar layout needs neither a lexical
 * scan nor a mutable map. Other layouts keep the general binding and expansion rules.
 */
internal fun SqlStatement.renderForCore(
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    fieldsMap: Map<String, Field> = emptyMap(),
    slotBindings: SqlSlotBindings? = null,
    parametersArePrepared: Boolean = false
): RenderedSql {
    val dialect = dataSource.sqlDialect
    val base = renderWithDefaultContext(dialect, parameterValues, deferNamedInputs = slotBindings == null)
    val order = base.parameterNames
    // A non-null slot scope must be validated after map reads and before any Codec.
    if (slotBindings == null && order is UniqueParameterOrder && base.slotOccurrences.isEmpty()) {
        return base.bindNamedInputs(order, parameterValues, dataSource, fieldsMap, parametersArePrepared)
    }
    slotBindings?.validateOccurrences(base.slotOccurrences, uniqueLayout = order is UniqueParameterOrder)
    if (base.parameterLayoutComplete) {
        if (base.slotOccurrences.isEmpty()) {
            if (parametersArePrepared || base.parameters.isEmpty()) return base
        } else if (order is UniqueParameterOrder && slotBindings != null) {
            return base.bindUniqueSlots(order, slotBindings, dataSource, fieldsMap, parametersArePrepared)
        }
    }
    return base.bindGeneralParameters(dialect, dataSource, parameterValues, fieldsMap, parametersArePrepared, slotBindings)
}

/**
 * Read a unique sequence of named inputs into the final row. Finish the entire
 * snapshot before looking up fields or running a Codec, since either callback may
 * mutate the input map. Each execution owns the row and all mutable map views.
 */
private fun RenderedSql.bindNamedInputs(
    order: UniqueParameterOrder,
    inputs: Map<String, Any?>,
    dataSource: KronosDataSourceWrapper,
    fieldsMap: Map<String, Field>,
    prepared: Boolean
): RenderedSql {
    if (order.size == 1) {
        val name = order[0]
        val raw = inputs[name]
        val value = if (prepared) raw else order.convertNamed(0, raw, dataSource, fieldsMap, listParameterOccurrences)
        return bindSingleInput(order, value, prepared)
    }
    val row = Array<Any?>(order.size) { inputs[order[it]] }
    if (!prepared) {
        for (index in row.indices) {
            // Logical names are unique, so the renderer's occurrence index
            // is also the value index. Recompute the JDBC width for this row.
            row[index] = order.convertNamed(index, row[index], dataSource, fieldsMap, listParameterOccurrences)
        }
    }
    return copy(parameters = IndexedParameters(order, row))
}

/** Resolve the current declaration only after the renderer has snapshotted all values. */
private fun UniqueParameterOrder.convertNamed(
    index: Int, value: Any?, dataSource: KronosDataSourceWrapper, fields: Map<String, Field>, lists: Set<Int>
): Any? = convertDatabaseValue(
    dataSource, fieldAt(index, fields), get(index), value,
    lists.isNotEmpty() && index in lists, null, null, null, null, null
)

/**
 * The template proved a one-to-one correspondence between logical names and slots.
 * A list stays in one cell until JDBC expansion. Convert its elements only on
 * the initial render, never when a prepared task is rendered again.
 * Resolve the current request in that order, independent of the order of DSL calls.
 * The parser can copy the row directly until a hook changes names or edits the map.
 */
private fun RenderedSql.bindUniqueSlots(
    order: UniqueParameterOrder,
    bindings: SqlSlotBindings,
    dataSource: KronosDataSourceWrapper,
    fieldsMap: Map<String, Field>,
    prepared: Boolean
): RenderedSql {
    val lists = listParameterOccurrences
    fun convertedValue(index: Int): Any? {
        val occurrence = slotOccurrences[index]
        // A unique template proved every ordinal is zero before the first conversion.
        return bindings.readUnique(occurrence.slotRef) { value, field, type, info, elementType, elementInfo ->
            if (prepared) value else {
                val key = occurrence.parameterName
                convertDatabaseValue(
                    dataSource, field ?: fieldsMap.fieldForParameter(key), key, value,
                    lists.isNotEmpty() && index in lists, null, type, info, elementType, elementInfo
                )
            }
        }
    }
    if (order.size == 1) return bindSingleInput(order, convertedValue(0), prepared)
    val row = Array<Any?>(slotOccurrences.size) { convertedValue(it) }
    // Share the index, never the converted row or a reference to the previous execution.
    return copy(parameters = IndexedParameters(order, row))
}

/**
 * Keep one logical value directly in its execution map. Only a frozen template
 * can supply a UniqueParameterOrder. Retain its list marker by identity so an
 * edited task cannot silently reuse the original expansion contract. Only a
 * fresh conversion owns its ArrayList snapshot. A prepared render may carry a
 * custom collection with side effects and must follow the ordinary list parser.
 */
private fun RenderedSql.bindSingleInput(order: UniqueParameterOrder, value: Any?, prepared: Boolean): RenderedSql {
    val expansion = listParameterOccurrences.takeIf { !prepared && it.size == 1 && 0 in it }
    return copy(parameters = IndexedParameters(order, order[0], value, expansion))
}

/**
 * Resolve named, repeated and expanding parameters in the dialect's final SQL.
 * Incomplete layouts also need lexical filtering before any values are converted.
 * A prepared render must bypass conversion, including list element conversion.
 */
private fun RenderedSql.bindGeneralParameters(
    dialect: SqlDialect,
    dataSource: KronosDataSourceWrapper,
    parameterValues: Map<String, Any?>,
    fieldsMap: Map<String, Field>,
    parametersArePrepared: Boolean,
    slotBindings: SqlSlotBindings?
): RenderedSql {
    // Only opaque SQL needs a lexical scan. Structured syntax already supplies the
    // final names, including repeated occurrences introduced by a dialect.
    val layout = if (parameterLayoutComplete) null else NamedParameterUtils.dialectLayout(sql, dialect)
    val scanned = if (parameterLayoutComplete) null else layout?.lexicalParameters
        ?: NamedParameterUtils.parameterNames(sql)
    val ordered = scanned?.ordered ?: parameterNames
    val slots = slotOccurrences
    // A lexical disagreement can shift every later list index. Reject it before
    // conversion rather than dropping a slot or expanding the wrong parameter.
    if (scanned != null && (slots.isNotEmpty() || listParameterOccurrences.isNotEmpty())) {
        check(ordered == parameterNames) { "SQL renderer and JDBC parser disagree on parameter order." }
    }
    val ordinary = parameters
    // The renderer has read all caller-owned inputs. Reuse its private snapshot when
    // possible and write slot values directly into the same result in binding order.
    val values: LinkedHashMap<String, Any?> = if (ordinary is LinkedHashMap && ordinary !== parameterValues) ordinary
        else LinkedHashMap<String, Any?>(ordinary.size + slots.size).apply { putAll(ordinary) }
    if (scanned != null) values.keys.retainAll(scanned.used)
    val expanded = if (listParameterOccurrences.isEmpty() || parametersArePrepared) emptySet()
        else listParameterOccurrences.mapNotNullTo(mutableSetOf()) { ordered.getOrNull(it) }
    if (!parametersArePrepared) {
        for (entry in values.entries) {
            entry.setValue(toDatabaseParameterValue(
                dataSource, fieldsMap, entry.key, entry.value, expandAsList = entry.key in expanded
            ))
        }
    }

    if (slots.isNotEmpty()) {
        val bindings = checkNotNull(slotBindings) {
            "Rendered SQL contains compiled slots without execution-local bindings."
        }
        appendSlotValues(bindings, values, expanded, dataSource, fieldsMap, parametersArePrepared)
    }
    val names = if (scanned == null || values.size == scanned.used.size) ordered else ordered.filter { it in values }
    if (layout != null) {
        return copy(parameters = NamedParameterUtils.DialectBindings(sql, layout, values), parameterNames = names)
    }
    return if (values === ordinary && names === parameterNames) this
        else copy(parameters = values, parameterNames = names)
}

/**
 * Mixed layouts may already contain a named value. Only the same previously prepared
 * object may alias it. Repeated slots resolve by source occurrence, not by name or
 * registration order, and only marked names request list conversion.
 */
private fun RenderedSql.appendSlotValues(
    bindings: SqlSlotBindings,
    values: MutableMap<String, Any?>,
    expanded: Set<String>,
    dataSource: KronosDataSourceWrapper,
    fieldsMap: Map<String, Field>,
    parametersArePrepared: Boolean
) {
    // Consume the slot descriptor directly, without a one-entry field map per value.
    for (index in slotOccurrences.indices) {
        val occurrence = slotOccurrences[index]
        val slot = bindings.binding(occurrence.slotRef, occurrence.occurrenceIndex)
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
