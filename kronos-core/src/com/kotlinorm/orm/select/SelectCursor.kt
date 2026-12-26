/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope

/** Complete a stable order before assigning hidden labels for keys absent from the visible projection. */
internal fun SelectContext<*, *, *>.prepareCursorOrdering(tableIndexes: List<KTableIndex>): List<Pair<Field, String>> {
    require(orderByItems.isNotEmpty()) { "Cursor pagination requires orderBy()." }
    requireCursorShape()

    val orderedFieldItems = orderByItems.map { item ->
        require(item is SelectOrderItem.FieldItem) { "Cursor pagination requires field-based orderBy items." }
        item
    }
    val keyCandidates = stableSourceKeyCandidates(tableIndexes)
    val orderedKeys = orderedFieldItems.map { cursorColumnKey(it.field) }.toSet()
    val stableKey = keyCandidates.firstOrNull { key ->
        key.all { cursorColumnKey(it) in orderedKeys }
    }

    if (stableKey == null) {
        val tieBreaker = requireNotNull(keyCandidates.firstOrNull()) {
            "Cursor pagination requires a primary key or unique key tie-breaker."
        }
        val missingTieBreakers = tieBreaker.filterNot { cursorColumnKey(it) in orderedKeys }
        if (missingTieBreakers.isNotEmpty()) {
            orderByItems = orderByItems + missingTieBreakers.map { field ->
                SelectOrderItem.FieldItem(field, SqlOrdering.Asc)
            }
        }
    }

    val usedOutputNames = projectionOutputNames().toMutableSet()
    return orderByItems
        .filterIsInstance<SelectOrderItem.FieldItem>()
        .map { it.field }
        .distinctBy { cursorColumnKey(it) }
        .filterNot { isCursorFieldReadableFromRows(it) }
        .map { field -> field to allocateCursorOnlyAlias(field, usedOutputNames) }
}

/** Prefer a hidden cursor label, then an existing output alias, then the field name. */
internal fun SelectContext<*, *, *>.resolveCursorValueLabel(field: Field): String =
    cursorOnlySelectFields.firstOrNull { (cursorField, _) ->
        cursorColumnKey(cursorField) == cursorColumnKey(field)
    }?.second
        ?: selectedFieldsByOutputName.entries.firstOrNull { (_, selected) ->
            cursorColumnKey(selected) == cursorColumnKey(field)
        }?.key
        ?: field.name

/** A derived query can only reuse keys whose entire projection is visible. */
internal fun SelectContext<*, *, *>.projectStableKeys(tableIndexes: List<KTableIndex>): List<List<String>> =
    stableSourceKeyCandidates(tableIndexes).mapNotNull { key ->
        key.map { field -> outputLabelForStableField(field) }
            .takeIf { labels -> labels.all { it != null } }
            ?.filterNotNull()
            ?.takeIf { labels -> labels.isNotEmpty() }
    }.distinct()

private fun SelectContext<*, *, *>.stableSourceKeyCandidates(tableIndexes: List<KTableIndex>): List<List<Field>> {
    sourceQuery?.let { query ->
        return query.outputStableKeyCandidates().mapNotNull { key ->
            key.map { outputName -> derivedSourceField(outputName) }
                .takeIf { fields -> fields.all { it != null } }
                ?.filterNotNull()
                ?.takeIf { fields -> fields.isNotEmpty() }
        }.distinctBy { key -> key.joinToString("|") { cursorColumnKey(it) } }
    }

    val candidates = buildList {
        primaryKey?.let { add(listOf(sourceBinding.bindField(it))) }
        tableIndexes
            .filter { it.type.equals("UNIQUE", ignoreCase = true) || it.method.equals("UNIQUE", ignoreCase = true) }
            .mapNotNull { index ->
                index.columns
                    .map { column -> allColumns.fieldByNameOrColumn(column) }
                    .takeIf { fields -> fields.all { it != null } }
                    ?.filterNotNull()
                    ?.map(sourceBinding::bindField)
                    ?.takeIf { fields -> fields.isNotEmpty() && fields.all { !it.nullable } }
            }
            .forEach(::add)
    }
    return candidates.distinctBy { key -> key.joinToString("|") { cursorColumnKey(it) } }
}

private fun SelectContext<*, *, *>.derivedSourceField(outputName: String): Field? =
    allColumns.firstOrNull { field -> sourceColumnName(field) == outputName }

private fun SelectContext<*, *, *>.outputLabelForStableField(field: Field): String? {
    if (selectAll) {
        return field.takeIf { candidate ->
            defaultSelectColumns.any { cursorColumnKey(it) == cursorColumnKey(candidate) }
        }?.let { it.name.ifBlank { it.columnName } }
    }
    return selectedFieldsByOutputName.entries.firstOrNull { (_, selected) ->
        cursorColumnKey(selected) == cursorColumnKey(field)
    }?.key
}

private fun List<Field>.fieldByNameOrColumn(name: String): Field? =
    firstOrNull { it.name == name || it.columnName == name }

private fun SelectContext<*, *, *>.isCursorFieldReadableFromRows(field: Field): Boolean =
    (selectAll && defaultSelectColumns.any { cursorColumnKey(it) == cursorColumnKey(field) }) ||
        selectedFieldsByOutputName.values.any { selected ->
            cursorColumnKey(selected) == cursorColumnKey(field)
        }

private fun SelectContext<*, *, *>.requireCursorShape() {
    require(!distinct) { "Cursor pagination does not support DISTINCT queries." }
    require(grouping == null && having == null) {
        "Cursor pagination does not support GROUP BY or HAVING queries."
    }
    val physical = physicalSelection
    require(if (physical == null) projectionItems.none { it.isAggregateProjection() }
        else physical.items.none { it.metadata?.scope == SqlSelectItemSourceScope.Aggregate }
    ) {
        "Cursor pagination does not support aggregate projections."
    }
}

private fun SelectContext<*, *, *>.projectionOutputNames(): Set<String> {
    if (selectAll) return defaultSelectColumns.mapTo(linkedSetOf()) { it.name.ifBlank { it.columnName } }
    physicalSelection?.let { return it.items.mapNotNullTo(linkedSetOf()) { item -> item.metadata?.outputName } }
    return projectionItems.mapNotNullTo(linkedSetOf()) { item ->
        when (item) {
            is KTableForSelect.ProjectionItem.FieldItem ->
                item.outputName ?: item.field.name.ifBlank { item.field.columnName }
            is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> item.alias
            is KTableForSelect.ProjectionItem.SelectItemValue ->
                (item.item as? SqlSelectItem.Expr)?.let { selectItem ->
                    selectItem.alias ?: selectItem.metadata?.outputName
                }
        }
    }
}

private fun allocateCursorOnlyAlias(field: Field, usedOutputNames: MutableSet<String>): String {
    val base = "__kronos_cursor_${field.name.ifBlank { field.columnName }}"
    var label = base
    var suffix = 0
    while (!usedOutputNames.reserveIgnoreCase(label)) {
        label = "${base}_${++suffix}"
    }
    return label
}

private fun MutableSet<String>.reserveIgnoreCase(name: String): Boolean {
    if (any { existing -> existing.equals(name, ignoreCase = true) }) return false
    return add(name)
}

private fun KTableForSelect.ProjectionItem.isAggregateProjection(): Boolean =
    this is KTableForSelect.ProjectionItem.SelectItemValue &&
        (item as? SqlSelectItem.Expr)?.metadata?.scope == SqlSelectItemSourceScope.Aggregate

private fun SelectContext<*, *, *>.cursorColumnKey(field: Field): String =
    if (sourceQuery != null) {
        "${sourceTableAlias ?: "q"}.${sourceColumnName(field)}"
    } else {
        "${field.tableName.ifBlank { tableName }}.${field.columnName}"
    }
