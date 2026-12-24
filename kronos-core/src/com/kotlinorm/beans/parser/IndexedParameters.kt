/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.parser

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Immutable name lookup shared by executions of a validated scalar statement. */
internal interface ParameterPositions {
    val positions: Map<String, Int>

    /** Mutable SQL hooks can change the spelling, order or multiplicity of the placeholders. */
    fun matchesOrder(names: List<String>): Boolean
}

/**
 * Each execution owns its converted values. Only the template's ordered name-to-index
 * lookup is shared. JDBC reads by name, so the usual path needs no per-column map nodes.
 *
 * A logging or mutation hook may request live entries or edit the map before binding.
 * Hand those operations to one standard ordered map, preserving iterator removal and
 * entry updates without exposing the template's keys as a mutable view.
 */
@OptIn(ExperimentalAtomicApi::class)
internal open class IndexedParameters<L : ParameterPositions>(
    internal val layout: L,
    row: Array<Any?>
) : AbstractMutableMap<String, Any?>(), OrderedSqlParameters {
    private val positions get() = layout.positions

    @Volatile
    private var indexed: Array<Any?>? = row

    /**
     * Never expose the original array to a JDBC caller. An edited SQL layout or
     * a live map view forces the parser to resolve the current names individually.
     */
    override fun copyValuesInOrder(names: List<String>): Array<Any?>? =
        if (layout.matchesOrder(names)) indexed?.copyOf() else null

    // A scalar write normally goes straight to JDBC. Keep only a publication slot
    // on that path, avoiding a Lazy delegate and its captured initializer on every row.
    private val expanded = AtomicReference<MutableMap<String, Any?>?>(null)

    /**
     * A hook may request a mutable view long after the initial bind. Materialize in
     * placeholder order and publish one map even if several observers inspect entries
     * simultaneously. As with LinkedHashMap, concurrent writes need external locking.
     */
    private fun editable(): MutableMap<String, Any?> {
        val source = indexed ?: return checkNotNull(expanded.load())
        val candidate = LinkedHashMap<String, Any?>(source.size + (source.size + 2) / HASH_CAPACITY_DIVISOR)
        for ((name, position) in positions) candidate[name] = source[position]

        // Retire the array before returning any live view. A losing observer must also
        // clear it so a subsequent parse sees edits even if the winner is suspended.
        val map = if (expanded.compareAndSet(null, candidate)) candidate else checkNotNull(expanded.load())
        indexed = null
        return map
    }

    override val size: Int get() = if (indexed != null) positions.size else editable().size

    override fun containsKey(key: String): Boolean =
        if (indexed != null) positions.containsKey(key) else editable().containsKey(key)

    override fun get(key: String): Any? {
        val source = indexed ?: return editable()[key]
        val position = positions[key] ?: return null
        return source[position]
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>> get() = editable().entries
    override fun put(key: String, value: Any?): Any? = editable().put(key, value)
    override fun remove(key: String): Any? = editable().remove(key)
    override fun clear() = editable().clear()
}

private const val HASH_CAPACITY_DIVISOR = 3
