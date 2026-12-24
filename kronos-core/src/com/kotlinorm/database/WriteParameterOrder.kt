/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.database

import com.kotlinorm.beans.parser.ParameterPositions
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.RenderedSql

/**
 * A frozen name list with an inverse lookup for writes such as SET name = ? WHERE id >= ? AND id < ?.
 * SET precedes WHERE in SQL even when the user called where first. No values or fields are retained.
 * Ordinary list equality lets the parser reject SQL hooks which changed the placeholder order.
 */
internal class WriteParameterOrder(
    private val names: List<String>,
    override val positions: Map<String, Int>
) : AbstractList<String>(), ParameterPositions {
    override val size: Int get() = names.size
    override fun get(index: Int): String = names[index]
    override fun matchesOrder(names: List<String>): Boolean = this.names == names
}

/**
 * Index only a complete one-to-one sequence of scalar slots when freezing the existing
 * DML template. A dialect may repeat a placeholder, and a raw fragment can hide names.
 * Both cases, as well as mixed named assignments and list expansion, keep the normal map.
 */
internal fun RenderedSql.snapshotWriteOrder(): List<String> {
    val names = buildList(parameterNames.size) { addAll(parameterNames) }
    if (!parameterLayoutComplete || parameters.isNotEmpty() || listParameterOccurrences.isNotEmpty() ||
        names.isEmpty() || names.size != slotOccurrences.size
    ) return names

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
    return if (positions.size == names.size) WriteParameterOrder(names, positions) else names
}
