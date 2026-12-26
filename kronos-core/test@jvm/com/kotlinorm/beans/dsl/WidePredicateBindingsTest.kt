/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.beans.dsl

import com.kotlinorm.syntax.expr.SqlParameter.SlotRef
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.RenderedSqlSlotOccurrence
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WidePredicateBindingsTest {
    private val slots = List(6) { SlotRef("range", it) }

    /** A detached plan must own both scalar operands and all overflow bindings after reassignment. */
    @Test
    fun copiedRangePreservesNullOperandsAndListElementDescriptors() {
        val info = StaticTypeInfo(StaticTypeRef("kotlin.Int", true))
        val scalar = typeOf<Int?>()
        val field = Field("id", "id", kType = scalar, typeInfo = info)
        val bindings = SqlSlotBindings()
        bindings.bindOperandValue(slots[0], null, field, scalar, info)
        bindings.bindOperandValue(slots[1], 8, field, scalar, info)
        val ids = SqlSlotBinding(listOf(1, null), field, typeOf<List<Int?>>(), null, scalar, info)
        slots.drop(2).forEach { bindings.bind(it, ids) }
        val copy = bindings.detachedCopy()
        slots.forEach { bindings.replace(it, SqlSlotBinding(-1, null)) }
        bindings.clear()

        // Simulate a renderer moving the compound terms into the opposite order.
        val order = slots.reversed().mapIndexed { index, slot -> RenderedSqlSlotOccurrence("p$index", slot, 0) }
        copy.validateOccurrences(order)
        copy.validateOccurrences(order, uniqueLayout = true)
        assertEquals(SqlSlotBinding(null, field, scalar, info), copy.readRecord(slots[0]))
        assertEquals(SqlSlotBinding(8, field, scalar, info), copy.readRecord(slots[1]))
        for (slot in slots.drop(2)) assertEquals(ids, copy.readRecord(slot))
        assertFailsWith<UnboundCompiledSqlSlotException> { bindings.readRecord(slots.last()) }
    }

    /** Reconstruct a codec input from the same six arguments the conversion callback receives. */
    private fun SqlSlotBindings.readRecord(slot: SlotRef): SqlSlotBinding =
        readUnique(slot) { value, field, type, info, elementType, elementInfo ->
            SqlSlotBinding(value, field, type, info, elementType, elementInfo)
        }

    /** Equal row width alone cannot prove that a duplicated predicate has a valid binding. */
    @Test
    fun shortAndWidePredicateLayoutsRejectDuplicateSlots() {
        for (width in 3..slots.size) {
            val bindings = SqlSlotBindings()
            val order = slots.take(width).mapIndexed { index, slot ->
                bindings.bind(slot, SqlSlotBinding(index, null))
                RenderedSqlSlotOccurrence("p$index", slot, 0)
            }
            bindings.validateOccurrences(order.reversed())
            val duplicate = order.dropLast(1) + order.first().copy(parameterName = "last")
            assertFailsWith<IllegalStateException> { bindings.validateOccurrences(duplicate) }
            val stale = order.dropLast(1) + order.last().copy(slotRef = SlotRef("foreign", 0))
            val error = assertFailsWith<CompiledSqlSlotOccurrenceMismatchException> {
                bindings.validateOccurrences(stale)
            }
            assertEquals(order.last().slotRef, error.slot)
            assertEquals(0, error.occurrenceCount)
        }
    }

    /** A missing prepared value must be distinguishable from an explicitly bound SQL NULL. */
    @Test
    fun preparedLayoutRequiresEveryNameEvenForNullableValues() {
        val order = slots.mapIndexed { index, slot -> RenderedSqlSlotOccurrence("p$index", slot, 0) }
        val values = order.associate { it.parameterName to null }
        val layout = RenderedSql("select :p0, :p1, :p2, :p3, :p4, :p5", values, slotOccurrences = order)
        val prepared = SqlSlotBindings().preparedFor(layout)
        assertEquals(values.keys, prepared.preparedParameterNames())
        assertNull(prepared.readRecord(slots.last()).value)
        assertFailsWith<IllegalStateException> { prepared.preparedFor(layout.copy(parameters = values - "p5")) }
    }
}
