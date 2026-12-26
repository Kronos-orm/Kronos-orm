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
    // The compiler hands us the operand parts directly. Retain them in the scope
    // until a public API, nested import or repeated occurrence needs a binding record.
    private var firstValue: SqlSlotBinding? = null
    private var operandField: Field? = null
    private var operandValue: Any? = null
    private var operandType: KType? = null
    private var operandInfo: StaticTypeInfo? = null
    private var secondSlot: SqlParameter.SlotRef? = null
    private var secondValue: SqlSlotBinding? = null
    private var secondOperandField: Field? = null
    private var secondOperandValue: Any? = null
    private var tail: SlotOverflow? = null
    private val repeats get() = tail?.repeats
    private val preparedNames get() = tail?.preparedNames

    private fun overflow(): SlotOverflow = tail ?: SlotOverflow().also { tail = it }

    private val size: Int
        get() = if (firstSlot == null) 0 else if (secondSlot == null) 1 else 2 + (tail?.size ?: 0)

    /**
     * Two scalar operands can share source descriptors only by identity. The fields
     * and values are independent, even for SQL NULL. A different type, a reused
     * subtree or a wider predicate keeps the regular distinct allocator.
     */
    internal fun bindOperandValue(
        slot: SqlParameter.SlotRef, value: Any?, field: Field, type: KType?, info: StaticTypeInfo?
    ): SqlParameter.SlotRef {
        if (isEmpty) {
            firstSlot = slot
            operandField = field
            operandValue = value
            operandType = type
            operandInfo = info
        } else if (secondSlot == null && operandField != null && type === operandType &&
            info === operandInfo && slot != firstSlot
        ) {
            secondSlot = slot
            secondOperandField = field
            secondOperandValue = value
        } else {
            return bindDistinct(slot, SqlSlotBinding(value, field, type, info))
        }
        return slot
    }

    /** Retained public records must stay immutable even if an assignment later replaces the operand. */
    private fun firstRecord(): SqlSlotBinding = firstValue ?: SqlSlotBinding(
        operandValue, checkNotNull(operandField), operandType, operandInfo
    ).also { firstValue = it }

    private fun secondRecord(): SqlSlotBinding = secondValue ?: SqlSlotBinding(
        secondOperandValue, checkNotNull(secondOperandField), operandType, operandInfo
    ).also { secondValue = it }

    /** A Codec may replace either slot before the other is read. */
    private fun releaseUnusedSource() {
        if (operandField == null && secondOperandField == null) {
            operandType = null
            operandInfo = null
        }
    }

    /** Check membership without forcing an immutable record for a private compiled operand. */
    private fun contains(slot: SqlParameter.SlotRef): Boolean =
        slot == firstSlot || slot == secondSlot || tail?.get(slot) != null

    /** An explicit SQL NULL is held inside a non-null binding and never means absence. */
    private fun lookup(slot: SqlParameter.SlotRef): SqlSlotBinding? = when (slot) {
        firstSlot -> firstRecord()
        secondSlot -> secondRecord()
        else -> tail?.get(slot)
    }

    /** Preserve insertion order for imports, snapshots and last-assignment wins. */
    private inline fun forEachSlot(action: (SqlParameter.SlotRef, SqlSlotBinding) -> Unit) {
        firstSlot?.let { action(it, firstRecord()) } ?: return
        secondSlot?.let { action(it, secondRecord()) } ?: return
        val rest = tail ?: return
        action(rest.first ?: return, checkNotNull(rest.value))
        rest.others?.let { for ((slot, value) in it) action(slot, value) }
    }

    /** Allocate a deterministic id only when a previously inserted subtree owns this slot. */
    internal fun availableSlot(slot: SqlParameter.SlotRef): SqlParameter.SlotRef {
        return if (!contains(slot)) slot else nextFreeSlot(slot)
    }

    /** Rebase a collision within this call site, including wraparound at the largest id. */
    private fun nextFreeSlot(slot: SqlParameter.SlotRef): SqlParameter.SlotRef {
        var id = slot.slotId
        do {
            id = if (id == Int.MAX_VALUE) 0 else id + 1
            val candidate = slot.copy(slotId = id)
            if (!contains(candidate)) return candidate
        } while (id != slot.slotId)
        error("Exhausted compiled SQL slots at ${slot.callSiteId}")
    }

    /**
     * A distinct assignment never represents another occurrence of a WHERE value.
     * Reserve its id and install the binding without a second lookup for repeats.
     */
    internal fun bindDistinct(slot: SqlParameter.SlotRef, binding: SqlSlotBinding): SqlParameter.SlotRef {
        if (put(slot, binding, replace = false)) return slot
        val destination = nextFreeSlot(slot)
        put(destination, binding, replace = false)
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
        copy.operandField = operandField
        copy.operandValue = operandValue
        copy.operandType = operandType
        copy.operandInfo = operandInfo
        copy.secondSlot = secondSlot
        copy.secondValue = secondValue
        copy.secondOperandField = secondOperandField
        copy.secondOperandValue = secondOperandValue
        copy.tail = tail?.detachedCopy()
    }

    /** Append one runtime value in source evaluation order for the referenced SQL slot. */
    fun bind(slot: SqlParameter.SlotRef, binding: SqlSlotBinding) {
        if (!put(slot, binding, replace = false)) repeated(slot).add(binding)
    }

    /**
     * Reserve keys in insertion order, testing each occupied position once. A
     * duplicate leaves the first value intact unless an assignment replaces it.
     * Predicate callers use the result to append a repeat or rebase a subtree.
     */
    private fun put(slot: SqlParameter.SlotRef, binding: SqlSlotBinding, replace: Boolean): Boolean {
        val first = firstSlot
        if (first == null) {
            firstSlot = slot
            firstValue = binding
            return true
        }
        if (slot == first) {
            if (replace) {
                operandField = null
                operandValue = null
                releaseUnusedSource()
                firstValue = binding
            }
            return false
        }
        val second = secondSlot
        if (second == null) {
            secondSlot = slot
            secondValue = binding
            return true
        }
        if (slot == second) {
            if (replace) {
                secondOperandField = null
                secondOperandValue = null
                releaseUnusedSource()
                secondValue = binding
            }
            return false
        }
        return overflow().put(slot, binding, replace)
    }

    /** A repeated call site keeps its original value at index zero. */
    private fun repeated(slot: SqlParameter.SlotRef): MutableList<SqlSlotBinding> {
        val extra = repeats ?: mutableMapOf<SqlParameter.SlotRef, MutableList<SqlSlotBinding>>()
            .also { overflow().repeats = it }
        return extra.getOrPut(slot) { ArrayList(1) }
    }

    /** A re-assignment replaces every previous occurrence of this particular target. */
    fun replace(slot: SqlParameter.SlotRef, binding: SqlSlotBinding) {
        put(slot, binding, replace = true)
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
        operandField = null
        operandValue = null
        operandType = null
        operandInfo = null
        secondSlot = null
        secondValue = null
        secondOperandField = null
        secondOperandValue = null
        tail = null
    }

    /** Whether this scope has any compiled values to transfer to its plan. */
    val isEmpty: Boolean get() = firstSlot == null

    /** Names already represented by prepared slots in an atomic task parameter map. */
    internal fun preparedParameterNames(): Set<String> = preparedNames.orEmpty()

    /** Only a follow-up render needs a set of previously prepared names. */
    private fun preparedNameSet(): MutableSet<String> =
        preparedNames ?: linkedSetOf<String>().also { overflow().preparedNames = it }

    /**
     * Consume the current slot in renderer order. Keep this read adjacent to conversion:
     * a previous Codec can replace a later binding, even after the layout was validated.
     * Dynamic and expanding inputs retain both the scalar and element descriptors.
     */
    internal inline fun <T> readUnique(
        slot: SqlParameter.SlotRef,
        consume: (Any?, Field?, KType?, StaticTypeInfo?, KType?, StaticTypeInfo?) -> T
    ): T {
        val first = slot == firstSlot
        val record = when {
            first -> firstValue
            slot == secondSlot -> secondValue
            else -> overflowBinding(slot)
        }
        // A single inline call site keeps the conversion and dialect checks out
        // of both branches. A record can itself contain explicit nulls.
        val value: Any?
        val field: Field?
        val type: KType?
        val info: StaticTypeInfo?
        if (record == null) {
            value = if (first) operandValue else secondOperandValue
            field = if (first) operandField else secondOperandField
            type = operandType
            info = operandInfo
        } else {
            value = record.value
            field = record.field
            type = record.sourceType
            info = record.sourceTypeInfo
        }
        return consume(value, field, type, info, record?.elementSourceType, record?.elementSourceTypeInfo)
    }

    private fun overflowBinding(slot: SqlParameter.SlotRef): SqlSlotBinding =
        tail?.get(slot) ?: throw UnboundCompiledSqlSlotException(slot, 0)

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
        if (repeats.isNullOrEmpty() && occurrences.size == size) {
            when (occurrences.size) {
                0 -> return
                1 -> if (occurrences[0].matches(firstSlot)) return
                2 -> {
                    // The renderer can move a SET parameter ahead of the WHERE clause.
                    val a = occurrences[0]
                    val b = occurrences[1]
                    if (a.matches(firstSlot) && b.matches(secondSlot) ||
                        a.matches(secondSlot) && b.matches(firstSlot)
                    ) return
                }
                else -> if (matchesDistinctSlots(occurrences, uniqueLayout)) return
            }
        }
        validateCounts(occurrences)
    }

    /** A unique slot is always consumed at ordinal zero, even for a null binding. */
    private fun RenderedSqlSlotOccurrence.matches(slot: SqlParameter.SlotRef?): Boolean =
        occurrenceIndex == 0 && slotRef == slot

    /**
     * A unique template has already proved the absence of duplicates. For other
     * layouts, check a short prefix directly and use linear counting on wide rows.
     * Equal cardinality and distinct members together prove exact coverage.
     */
    private fun matchesDistinctSlots(occurrences: List<RenderedSqlSlotOccurrence>, uniqueLayout: Boolean): Boolean {
        if (!uniqueLayout && occurrences.size > MAX_DIRECT_SLOT_CHECKS) return false
        for (index in occurrences.indices) {
            val item = occurrences[index]
            if (item.occurrenceIndex != 0 || !contains(item.slotRef)) return false
            if (!uniqueLayout && occurrences.hasEarlierSlot(index, item.slotRef)) return false
        }
        return true
    }

    /** Scan only the short, unverified prefix. A duplicate requires full occurrence counting. */
    private fun List<RenderedSqlSlotOccurrence>.hasEarlierSlot(index: Int, slot: SqlParameter.SlotRef): Boolean {
        for (prior in 0 until index) {
            if (this[prior].slotRef == slot) return true
        }
        return false
    }

    /**
     * Repeated subtrees need a full ordinal check. Keep diagnostic construction
     * here as well so a stale cached layout reports the same missing or extra key.
     */
    private fun validateCounts(occurrences: List<RenderedSqlSlotOccurrence>) {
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
 * Repeats and prepared names are uncommon on a direct render. Store their references
 * here to make room for a second scalar without growing every empty or single-slot
 * scope. The third distinct slot still needs no hash table.
 */
private class SlotOverflow {
    var repeats: MutableMap<SqlParameter.SlotRef, MutableList<SqlSlotBinding>>? = null
    var preparedNames: MutableSet<String>? = null
    var first: SqlParameter.SlotRef? = null
        private set
    var value: SqlSlotBinding? = null
        private set
    var others: LinkedHashMap<SqlParameter.SlotRef, SqlSlotBinding>? = null
        private set

    val size: Int get() = if (first == null) 0 else 1 + (others?.size ?: 0)

    /**
     * Return true only for newly reserved slots. Replacements preserve insertion
     * order, and a repeated predicate must leave the initial binding untouched.
     */
    fun put(slot: SqlParameter.SlotRef, binding: SqlSlotBinding, replace: Boolean): Boolean {
        if (first == null) {
            first = slot
            value = binding
            return true
        }
        if (slot == first) {
            if (replace) value = binding
            return false
        }
        // The first overflow slot needs no map. Allocate one only for later keys.
        val rest = others ?: LinkedHashMap<SqlParameter.SlotRef, SqlSlotBinding>(INITIAL_SLOT_OVERFLOW_CAPACITY)
            .also { others = it }
        if (!replace && slot in rest) return false
        return rest.put(slot, binding) == null
    }

    /** A nullable SQL argument still has a non-null binding. */
    operator fun get(slot: SqlParameter.SlotRef): SqlSlotBinding? =
        if (slot == first) value else others?.get(slot)

    /** A retained builder may replace any binding after its plan has been captured. */
    fun detachedCopy() = SlotOverflow().also { copy ->
        copy.first = first
        copy.value = value
        copy.others = others?.let { LinkedHashMap(it) }
        copy.repeats = repeats?.mapValuesTo(mutableMapOf()) { it.value.toMutableList() }
        copy.preparedNames = preparedNames?.toMutableSet()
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
