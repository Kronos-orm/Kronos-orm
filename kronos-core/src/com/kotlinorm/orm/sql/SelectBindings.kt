/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.sql

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.statement.SqlQuery

/**
 * Snapshot before running any nested query or dialect callback. A small filter only
 * needs name lookups, so copy its references without creating two hash tables.
 * Patches, nested queries and cursor predicates each request writable storage before
 * appending names. Repeated requests share the same maps and suffix counter.
 */
internal class SelectBindings(
    slots: SqlSlotBindings?,
    capturedValues: Map<String, Any?>,
    capturedFields: Map<String, Field>,
    patches: Map<String, Any?>,
    private var borrowedSlots: Boolean = false
) {
    // A private WHERE scope is immutable while rendering. Every previously
    // exposed scope must be copied before any user code can edit its bindings.
    private var scope = slots?.takeUnless { it.isEmpty && it.preparedParameterNames().isEmpty() }
        ?.let { if (borrowedSlots) it else it.detachedCopy() }

    /** A nested query reserves names in its parent. Detach once before the first import. */
    val slots: SqlSlotBindings
        get() {
            val current = scope
            if (current != null && !borrowedSlots) return current
            val writable = current?.detachedCopy() ?: SqlSlotBindings()
            borrowedSlots = false
            scope = writable
            return writable
        }

    /** Read only. An immediate render can borrow the builder's private scope. */
    val boundSlots: SqlSlotBindings? get() = scope?.takeUnless { it.isEmpty }

    var values = capturedValues.snapshot()
        private set
    var fields = capturedFields.snapshot()
        private set
    private var counter: MutableMap<String, Int>? = null

    init {
        if (patches.isNotEmpty()) writableValues().putAll(patches)
    }

    /** Keep the original encounter order, including entries whose value is null. */
    private fun <T> Map<String, T>.snapshot(): Map<String, T> = when {
        this is SmallBindings || this is BatchBindings -> this
        isEmpty() -> emptyMap()
        size == 1 -> toMap()
        size == 2 -> SmallBindings.capture(entries.iterator())
        else -> LinkedHashMap(this)
    }

    /** Only reuse a map allocated for this plan. Never mutate a callback's original map. */
    fun writableValues(): MutableMap<String, Any?> =
        values.editable().also { values = it }

    /** Fields and values may have different sizes, especially for user-supplied parameters. */
    fun writableFields(): MutableMap<String, Field> =
        fields.editable().also { fields = it }

    /** Small standard maps can be read-only on Native. Expand them before editing. */
    private fun <T> Map<String, T>.editable(): MutableMap<String, T> =
        if (size > 1 && this is LinkedHashMap) this else LinkedHashMap(this)

    /** Projection, source and ordering subqueries all write to the same namespace. */
    fun materialize(query: KSelectable<*>, dataSource: KronosDataSourceWrapper): SqlQuery {
        val names = counter ?: mutableMapOf<String, Int>().also { counter = it }
        return query.materializeSqlQuery(
            writableValues(), names, dataSource, writableFields(), slots
        )
    }
}

/**
 * Capture one or two named bindings by value. A missing second name signals a
 * single entry, so a null value in either position still reserves its name.
 * Enumeration is needed only when a subquery imports or extends this scope.
 */
internal class SmallBindings<T>(
    private val firstName: String,
    private val firstValue: T,
    private val secondName: String? = null,
    private val secondValue: T = firstValue
) : AbstractMap<String, T>() {
    init {
        require(firstName != secondName) { "Binding names must be distinct" }
    }

    override val size: Int get() = if (secondName == null) 1 else 2
    override fun containsKey(key: String): Boolean = key == firstName || key == secondName
    override fun get(key: String): T? = when (key) {
        firstName -> firstValue
        secondName -> secondValue
        else -> null
    }

    override val entries: Set<Map.Entry<String, T>>
        get() = if (secondName == null) mapOf(firstName to firstValue).entries
        else mapOf(firstName to firstValue, secondName to secondValue).entries

    companion object {
        /** Copy the first pair before advancing an iterator that may reuse a live entry. */
        fun <T> capture(source: Iterator<Map.Entry<String, T>>): SmallBindings<T> {
            val first = source.next()
            val name = first.key
            val value = first.value
            val second = source.next()
            return SmallBindings(name, value, second.key, second.value)
        }
    }
}

/**
 * Capture a batch of generated names exactly once. No mutable entry from the
 * caller is retained. A later patch or user edit must take a writable copy, but
 * an ordinary plan can share the frozen map with its source query.
 */
internal class BatchBindings(
    capacity: Int,
    fill: MutableMap<String, Any?>.() -> Unit
) : AbstractMap<String, Any?>() {
    private val snapshot = buildMap(capacity, fill)
    override val entries: Set<Map.Entry<String, Any?>> get() = snapshot.entries
    override val size: Int get() = snapshot.size
    override fun containsKey(key: String): Boolean = snapshot.containsKey(key)
    override fun get(key: String): Any? = snapshot[key]
}
