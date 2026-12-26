/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.database

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.FrozenParameterNames
import com.kotlinorm.beans.parser.ParameterPositions
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.utils.fieldForNormalizedParameter
import kotlin.concurrent.Volatile

/**
 * A frozen name list with an inverse lookup for SELECT and mutation templates.
 * Use the final SQL order, which may differ from registration order across ON, WHERE or SET.
 * No values or fields are retained.
 */
internal class UniqueParameterOrder(
    private val names: List<String>,
    override val positions: Map<String, Int>,
    private val normalizedNames: Array<String>? = null
) : AbstractList<String>(), ParameterPositions {
    override val size: Int get() = names.size
    override fun get(index: Int): String = names[index]

    /**
     * Repeated generated names share their normalized spelling across executions.
     * Never retain the resolved field: exact aliases, patches and a preceding
     * conversion may change the metadata before this parameter is processed.
     */
    fun fieldAt(index: Int, fields: Map<String, Field>): Field? {
        val name = names[index]
        return fields[name] ?: fields.fieldForNormalizedParameter(normalizedNames?.get(index) ?: name)
    }

    @Volatile
    private var verified: FrozenParameterNames? = null

    /**
     * Compare each lexical layout in full before sharing its identity. Edits to
     * SQL or parser cache replacement produce a different immutable name vector.
     * Caller-owned lists must always be checked, even on repeated use.
     */
    override fun matchesOrder(names: List<String>): Boolean {
        if (names === verified) return true
        if (size != names.size) return false
        for (index in names.indices) {
            if (this.names[index] != names[index]) return false
        }
        if (names is FrozenParameterNames) verified = names
        return true
    }
}

/**
 * Index the logical names before JDBC expands an IN operand. Each SELECT slot
 * must own one distinct name, even when it contains several values. The actual
 * width belongs to the current execution. Null [selectKeys] denotes a mutation,
 * where the existing batch binder still requires one scalar per placeholder.
 * Mixed layouts and repeated placeholders retain full occurrence validation.
 */
internal fun RenderedSql.snapshotUniqueParameterOrder(selectKeys: List<String>? = null): List<String> {
    val names = buildList(parameterNames.size) { addAll(parameterNames) }
    if (!parameterLayoutComplete || names.isEmpty()) return names

    // The renderer reads distinct map keys in encounter order. Requiring that exact
    // sequence preserves both callback order and one lookup per distinct name.
    if (slotOccurrences.isEmpty()) {
        if (parameters.size != names.size || names != selectKeys) return names
        val positions = buildMap<String, Int>(names.size) {
            for (index in names.indices) put(names[index], index)
        }
        val normalized = if (names.any { '@' in it }) Array(names.size) { names[it].substringBefore('@') } else null
        return UniqueParameterOrder(names, positions, normalized)
    }
    if (selectKeys == null && listParameterOccurrences.isNotEmpty()) return names
    if (parameters.isNotEmpty() || names.size != slotOccurrences.size) return names

    // Prove uniqueness once on publication. Repeated source slots and dialect
    // replays retain occurrence-by-occurrence validation at execution time.
    val unique = HashSet<SqlParameter.SlotRef>(names.size)
    val positions = buildMap<String, Int>(names.size) {
        for (index in names.indices) {
            val name = names[index]
            val occurrence = slotOccurrences[index]
            if (name == occurrence.parameterName && occurrence.occurrenceIndex == 0 && unique.add(occurrence.slotRef)) {
                put(name, index)
            }
        }
    }
    return if (positions.size == names.size) UniqueParameterOrder(names, positions) else names
}
