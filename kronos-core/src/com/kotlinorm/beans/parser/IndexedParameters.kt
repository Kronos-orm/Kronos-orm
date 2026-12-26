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
internal open class IndexedParameters<L : ParameterPositions> private constructor(
    internal val layout: L,
    initial: Any?,
    private val singleName: String?,
    internal val singleExpansion: Set<Int>?
) : AbstractMutableMap<String, Any?>(), OrderedSqlParameters {
    constructor(layout: L, row: Array<Any?>) : this(layout, row, null, null)
    constructor(layout: L, name: String, value: Any?, expansion: Set<Int>?) : this(layout, value, name, expansion)

    // A single value can itself be null, an array or even a Map. The name, not
    // the value's runtime type, distinguishes it from an array of multiple cells.
    private object Retired

    private val positions get() = layout.positions

    @Volatile
    private var indexed: Any? = initial

    /** A retired row or empty list must use the ordinary parser before checkout. */
    fun listWidth(name: String): Int {
        val current = indexed
        return if (singleName == name && current is ArrayList<*>) current.size else 0
    }

    /**
     * Never expose the original array to a JDBC caller. An edited SQL layout or
     * a live map view forces the parser to resolve the current names individually.
     */
    override fun copyValuesInOrder(names: List<String>): Array<Any?>? {
        val source = indexed
        if (source === Retired || !layout.matchesOrder(names)) return null
        if (singleName != null) return arrayOf(source)
        @Suppress("UNCHECKED_CAST")
        return (source as Array<Any?>).copyOf()
    }

    // A scalar write normally goes straight to JDBC. Keep only a publication slot
    // on that path, avoiding a Lazy delegate and its captured initializer on every row.
    private val expanded = AtomicReference<MutableMap<String, Any?>?>(null)

    /**
     * A hook may request a mutable view long after the initial bind. Materialize in
     * placeholder order and publish one map even if several observers inspect entries
     * simultaneously. As with LinkedHashMap, concurrent writes need external locking.
     */
    private fun editable(): MutableMap<String, Any?> {
        val source = indexed
        if (source === Retired) return checkNotNull(expanded.load())
        val count = positions.size
        val candidate = LinkedHashMap<String, Any?>(count + (count + 2) / HASH_CAPACITY_DIVISOR)
        if (singleName != null) {
            candidate[singleName] = source
        } else {
            val row = source as Array<*>
            for ((name, position) in positions) candidate[name] = row[position]
        }

        // Retire the array before returning any live view. A losing observer must also
        // clear it so a subsequent parse sees edits even if the winner is suspended.
        val map = if (expanded.compareAndSet(null, candidate)) candidate else checkNotNull(expanded.load())
        indexed = Retired
        return map
    }

    override val size: Int get() = if (indexed !== Retired) positions.size else editable().size

    override fun containsKey(key: String): Boolean =
        if (indexed !== Retired) positions.containsKey(key) else editable().containsKey(key)

    override fun get(key: String): Any? {
        val source = indexed
        if (source === Retired) return editable()[key]
        if (singleName != null) return if (key == singleName) source else null
        val position = positions[key] ?: return null
        return (source as Array<*>)[position]
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>> get() = editable().entries
    override fun put(key: String, value: Any?): Any? = editable().put(key, value)
    override fun remove(key: String): Any? = editable().remove(key)
    override fun clear() = editable().clear()
}

private const val HASH_CAPACITY_DIVISOR = 3
