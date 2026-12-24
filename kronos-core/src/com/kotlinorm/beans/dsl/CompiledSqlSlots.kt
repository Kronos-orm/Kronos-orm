/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.dsl

import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.RenderedSqlSlotOccurrence
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.reflect.KType

/**
 * Execution-local metadata for one use of a compiled SQL parameter slot.
 *
 * The source type describes the Kotlin expression supplying [value]. The target type and
 * storage rules remain on [field]. Static descriptors are passed from FIR for erased and
 * value-class values instead of being inferred from a cached AST node.
 */
data class SqlSlotBinding(
    val value: Any?,
    val field: Field?,
    val sourceType: KType? = null,
    val sourceTypeInfo: StaticTypeInfo? = null,
    val elementSourceType: KType? = null,
    val elementSourceTypeInfo: StaticTypeInfo? = null
)

/**
 * Values accumulated while one query is built. This object must never enter the shared AST
 * cache. A slot can have multiple bindings when its cached subtree is inserted repeatedly.
 */
class SqlSlotBindings {
    // A seek uses one slot and a half-open range uses two. Keep both directly in the
    // scope across predicate capture, import and planning. Wider clauses append in order.
    private var firstSlot: SqlParameter.SlotRef? = null
    private var firstValue: SqlSlotBinding? = null
    private var secondSlot: SqlParameter.SlotRef? = null
    private var secondValue: SqlSlotBinding? = null
    private var tail: SlotOverflow? = null
    private var repeats: MutableMap<SqlParameter.SlotRef, MutableList<SqlSlotBinding>>? = null

    private val size: Int
        get() = if (firstSlot == null) 0 else if (secondSlot == null) 1 else 2 + (tail?.size ?: 0)

    /** An explicit SQL NULL is held inside a non-null binding and never means absence. */
    private fun lookup(slot: SqlParameter.SlotRef): SqlSlotBinding? = when (slot) {
        firstSlot -> firstValue
        secondSlot -> secondValue
        else -> tail?.get(slot)
    }

    /**
     * Maintain the first occurrence at its original insertion position on replacement.
     * No key is removed individually, so the first two positions never need compaction.
     */
    private fun put(slot: SqlParameter.SlotRef, value: SqlSlotBinding) {
        when {
            firstSlot == null || firstSlot == slot -> {
                firstSlot = slot
                firstValue = value
            }
            secondSlot == null || secondSlot == slot -> {
                secondSlot = slot
                secondValue = value
            }
            else -> {
                val rest = tail
                if (rest == null) tail = SlotOverflow(slot, value) else rest.put(slot, value)
            }
        }
    }

    /** Preserve insertion order for imports, snapshots and last-assignment wins. */
    private inline fun forEachSlot(action: (SqlParameter.SlotRef, SqlSlotBinding) -> Unit) {
        firstSlot?.let { action(it, checkNotNull(firstValue)) } ?: return
        secondSlot?.let { action(it, checkNotNull(secondValue)) } ?: return
        val rest = tail ?: return
        action(rest.first, rest.value)
        rest.others?.let { for ((slot, value) in it) action(slot, value) }
    }

    private var preparedNames: MutableSet<String>? = null

    /** Allocate a deterministic id only when a previously inserted subtree owns this slot. */
    internal fun availableSlot(slot: SqlParameter.SlotRef): SqlParameter.SlotRef {
        if (lookup(slot) == null) return slot
        var id = slot.slotId
        do {
            id = if (id == Int.MAX_VALUE) 0 else id + 1
            val candidate = slot.copy(slotId = id)
            if (lookup(candidate) == null) return candidate
        } while (id != slot.slotId)
        error("Exhausted compiled SQL slots at ${slot.callSiteId}")
    }

    /**
     * A distinct assignment never represents another occurrence of a WHERE value.
     * Reserve its id and install the binding without a second lookup for repeats.
     */
    internal fun bindDistinct(slot: SqlParameter.SlotRef, binding: SqlSlotBinding): SqlParameter.SlotRef {
        val destination = availableSlot(slot)
        put(destination, binding)
        return destination
    }

    /**
     * Reserve child ids before the SQL planner can move one clause ahead of another.
     * Only collisions require a replacement map. The child and any cached trees remain
     * untouched, including when a query is inserted more than once in a UNION.
     */
    internal fun importSlots(source: SqlSlotBindings): Map<SqlParameter.SlotRef, SqlParameter.SlotRef> {
        require(source !== this) { "A slot scope cannot import itself" }
        if (isEmpty && preparedNames == null) {
            source.copyIntoEmpty(this)
            return emptyMap()
        }
        var changes: MutableMap<SqlParameter.SlotRef, SqlParameter.SlotRef>? = null
        source.forEachSlot { slot, value ->
            val destination = bindDistinct(slot, value)
            if (destination != slot) {
                val map = changes ?: mutableMapOf<SqlParameter.SlotRef, SqlParameter.SlotRef>().also { changes = it }
                map[slot] = destination
            }
            source.repeats?.get(slot)?.let { repeated(destination).addAll(it) }
        }
        source.preparedNames?.let { names -> preparedNameSet().addAll(names) }
        return changes.orEmpty()
    }

    /** Planning may add nested scopes, but must never append them to the reusable builder. */
    internal fun detachedCopy() = SqlSlotBindings().also { copyIntoEmpty(it) }

    /**
     * A fresh query imports its first predicate without collision lookup or rebasing.
     * Never share mutable storage with a retained callback, including repeat lists and
     * prepared parameter names. Slot identifiers and binding records are immutable.
     */
    private fun copyIntoEmpty(copy: SqlSlotBindings) {
        copy.firstSlot = firstSlot
        copy.firstValue = firstValue
        copy.secondSlot = secondSlot
        copy.secondValue = secondValue
        copy.tail = tail?.detachedCopy()
        repeats?.forEach { (slot, values) -> copy.repeated(slot).addAll(values) }
        preparedNames?.let { copy.preparedNames = it.toMutableSet() }
    }

    /** Append one runtime value in source evaluation order for the referenced SQL slot. */
    fun bind(slot: SqlParameter.SlotRef, binding: SqlSlotBinding) {
        if (lookup(slot) == null) put(slot, binding)
        else repeated(slot).add(binding)
    }

    /** A repeated call site keeps its original value at index zero. */
    private fun repeated(slot: SqlParameter.SlotRef): MutableList<SqlSlotBinding> {
        val extra = repeats ?: mutableMapOf<SqlParameter.SlotRef, MutableList<SqlSlotBinding>>().also { repeats = it }
        return extra.getOrPut(slot) { ArrayList(1) }
    }

    /** A re-assignment replaces every previous occurrence of this particular target. */
    fun replace(slot: SqlParameter.SlotRef, binding: SqlSlotBinding) {
        put(slot, binding)
        repeats?.remove(slot)
    }

    /** Append all occurrences in source order, even when the destination already owns the slot. */
    fun merge(other: SqlSlotBindings) {
        val source = if (other === this) detachedCopy() else other
        source.forEachSlot { slot, value ->
            bind(slot, value)
            source.repeats?.get(slot)?.let { repeated(slot).addAll(it) }
        }
    }

    /** Assignment uses the last value. Predicate merges keep their full occurrence sequence. */
    fun replaceWith(other: SqlSlotBindings) {
        other.forEachSlot { slot, value ->
            replace(slot, other.repeats?.get(slot)?.last() ?: value)
        }
    }

    /** Remove bindings before copying a different query state into this builder. */
    fun clear() {
        firstSlot = null
        firstValue = null
        secondSlot = null
        secondValue = null
        tail = null
        repeats = null
        preparedNames = null
    }

    /** Whether this scope has any compiled values to transfer to its plan. */
    val isEmpty: Boolean get() = firstSlot == null

    /** Names already represented by prepared slots in an atomic task parameter map. */
    internal fun preparedParameterNames(): Set<String> = preparedNames.orEmpty()

    /** Only a follow-up render needs a set of previously prepared names. */
    private fun preparedNameSet(): MutableSet<String> =
        preparedNames ?: linkedSetOf<String>().also { preparedNames = it }

    /** Return the binding at one final-AST occurrence, or fail before JDBC sees an unbound slot. */
    fun binding(slot: SqlParameter.SlotRef, occurrenceIndex: Int): SqlSlotBinding =
        (if (occurrenceIndex == 0) lookup(slot) else repeats?.get(slot)?.getOrNull(occurrenceIndex - 1))
            ?: throw UnboundCompiledSqlSlotException(slot, occurrenceIndex)

    /**
     * Check both multiplicity and occurrence order before the first Codec callback.
     * A dialect can replay a placeholder, but that replay reuses the original name
     * and does not reserve another occurrence. Duplicate indexes must never reuse a
     * value when a second source use was supposed to bind something different.
     */
    internal fun validateOccurrences(occurrences: List<RenderedSqlSlotOccurrence>, uniqueLayout: Boolean = false) {
        // Most statements have a handful of independent slots. Check multiplicity
        // without a temporary map, also catching a repeated slot hiding a missing one.
        val direct = uniqueLayout || occurrences.size <= MAX_DIRECT_SLOT_CHECKS
        if (direct && occurrences.size == size && repeats.isNullOrEmpty()) {
            var unique = true
            for (index in occurrences.indices) {
                val occurrence = occurrences[index]
                if (occurrence.occurrenceIndex != 0 || lookup(occurrence.slotRef) == null) {
                    unique = false
                    break
                }
                // A frozen scalar DML layout already proved its slot ids are distinct.
                // Still resolve every id before a codec is allowed to observe any value.
                if (!uniqueLayout) {
                    for (prior in 0 until index) {
                        if (occurrences[prior].slotRef == occurrence.slotRef) unique = false
                    }
                }
            }
            if (unique) return
        }
        // Remove matched entries as we go. Any leftover occurrence lacks a binding.
        val counts = HashMap<SqlParameter.SlotRef, Int>(occurrences.size)
        for (item in occurrences) {
            val expected = counts[item.slotRef] ?: 0
            check(item.occurrenceIndex == expected) {
                "Expected occurrence $expected for slot ${item.slotRef}, got ${item.occurrenceIndex}."
            }
            counts[item.slotRef] = expected + 1
        }
        forEachSlot { slot, _ ->
            val size = 1 + (repeats?.get(slot)?.size ?: 0)
            val count = counts.remove(slot) ?: 0
            if (count != size) throw CompiledSqlSlotOccurrenceMismatchException(slot, count, size)
        }
        if (counts.isNotEmpty()) {
            val (slot, count) = counts.entries.first()
            throw CompiledSqlSlotOccurrenceMismatchException(slot, count, 0)
        }
    }

    /** Snapshot mutable lists before the query scope is released to planning or execution. */
    fun snapshot(): Map<SqlParameter.SlotRef, List<SqlSlotBinding>> {
        val result = LinkedHashMap<SqlParameter.SlotRef, List<SqlSlotBinding>>(size)
        forEachSlot { slot, value ->
            val rest = repeats?.get(slot)
            result[slot] = if (rest == null) listOf(value) else buildList(rest.size + 1) {
                add(value)
                addAll(rest)
            }
        }
        return result
    }

    /**
     * Rebind already-prepared values in final renderer order for a later SQL wrapper render.
     * The first render has already performed each Codec conversion. These detached bindings
     * therefore intentionally omit Fields and source types so a prepared value is not encoded twice.
     */
    fun preparedFor(rendered: RenderedSql): SqlSlotBindings {
        val prepared = SqlSlotBindings()
        for (occurrence in rendered.slotOccurrences) {
            check(occurrence.parameterName in rendered.parameters) {
                "Rendered SQL has no prepared value for compiled slot '${occurrence.parameterName}'."
            }
            prepared.bind(
                occurrence.slotRef,
                SqlSlotBinding(value = rendered.parameters[occurrence.parameterName], field = null)
            )
            prepared.preparedNameSet().add(occurrence.parameterName)
        }
        return prepared
    }
}

/**
 * Keep the first overflow entry in the holder itself. A range with one SET value
 * needs no hash table, and a zero-, one- or two-slot scope stays the same size.
 * Wider operations retain indexed lookup and insertion order after this entry.
 */
private class SlotOverflow(val first: SqlParameter.SlotRef, var value: SqlSlotBinding) {
    var others: LinkedHashMap<SqlParameter.SlotRef, SqlSlotBinding>? = null
        private set

    val size: Int get() = 1 + (others?.size ?: 0)

    /** Updating a captured assignment never moves its position relative to other slots. */
    fun put(slot: SqlParameter.SlotRef, binding: SqlSlotBinding) {
        if (slot == first) {
            value = binding
        } else {
            val rest = others ?: LinkedHashMap<SqlParameter.SlotRef, SqlSlotBinding>(INITIAL_SLOT_OVERFLOW_CAPACITY)
                .also { others = it }
            rest[slot] = binding
        }
    }

    /** A nullable SQL argument still has a non-null binding. */
    operator fun get(slot: SqlParameter.SlotRef): SqlSlotBinding? =
        if (slot == first) value else others?.get(slot)

    /** A retained builder may replace any binding after its plan has been captured. */
    fun detachedCopy() = SlotOverflow(first, value).also { copy ->
        copy.others = others?.let { LinkedHashMap(it) }
    }
}

/** Reports a syntax-tree slot whose execution-local value was not registered. */
class UnboundCompiledSqlSlotException(
    val slot: SqlParameter.SlotRef,
    val occurrenceIndex: Int
) : IllegalStateException(
    "No runtime binding for compiled SQL slot ${slot.callSiteId}/${slot.slotId} occurrence $occurrenceIndex."
)

/** Reports a binding scope whose merged values do not match the final rendered SQL. */
class CompiledSqlSlotOccurrenceMismatchException(
    val slot: SqlParameter.SlotRef,
    val occurrenceCount: Int,
    val bindingCount: Int
) : IllegalStateException(
    "Compiled SQL slot ${slot.callSiteId}/${slot.slotId} has $occurrenceCount rendered occurrence(s) and $bindingCount runtime binding(s)."
)

private const val INITIAL_SLOT_OVERFLOW_CAPACITY = 4
private const val MAX_DIRECT_SLOT_CHECKS = 4
