/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.parser.OrderedSqlParameters
import kotlin.concurrent.Volatile

/**
 * Each execution owns its converted values. Only the template's ordered name-to-index
 * lookup is shared. JDBC reads by name, so the usual path needs no per-column map nodes.
 *
 * A logging or mutation hook may request live entries or edit the map before binding.
 * Hand those operations to one standard ordered map, preserving iterator removal and
 * entry updates without exposing the template's keys as a mutable view.
 */
internal class InsertParameters(
    private val positions: Map<String, Int>,
    row: Array<Any?>,
    private val orderedNames: List<String>
) : AbstractMutableMap<String, Any?>(), OrderedSqlParameters {
    @Volatile
    private var indexed: Array<Any?>? = row

    /**
     * The template retains the parser's frozen names only for a one-to-one layout.
     * Identity rejects SQL edits and cache replacements without scanning the column list.
     * An editable view retires the original array, so later binds read the live map.
     */
    override fun copyValuesInOrder(names: List<String>): Array<Any?>? =
        if (names === orderedNames) indexed?.copyOf() else null

    // Synchronize only the first request for an editable view. Dropping the array also
    // releases the original references when a hook removes or replaces a large value.
    private val editable by lazy {
        val source = checkNotNull(indexed)
        val result = LinkedHashMap<String, Any?>(source.size + (source.size + 2) / 3)
        for ((name, position) in positions) result[name] = source[position]
        indexed = null
        result
    }

    override val size: Int get() = if (indexed != null) positions.size else editable.size

    override fun containsKey(key: String): Boolean =
        if (indexed != null) positions.containsKey(key) else editable.containsKey(key)

    override fun get(key: String): Any? {
        val source = indexed ?: return editable[key]
        val position = positions[key] ?: return null
        return source[position]
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>> get() = editable.entries
    override fun put(key: String, value: Any?): Any? = editable.put(key, value)
    override fun remove(key: String): Any? = editable.remove(key)
    override fun clear() = editable.clear()
}
