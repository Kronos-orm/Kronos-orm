/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.ProjectionResultColumns
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.exceptions.ConflictingResultColumnLabels
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ResultMappingPolicyTest {
    /** Direct lookup, iteration and task validation must agree on the same immutable aliases. */
    @Test
    fun smallProjectionPreservesAliasesAndConflicts() {
        val id = ResultColumnMetadata(typeOf<Int>(), columnLabel = "id")
        val name = ResultColumnMetadata(typeOf<String?>(), columnLabel = "name")
        val pair = ProjectionResultColumns(id, name)
        val labels = linkedMapOf("id" to id, "name" to name)
        assertEquals<Map<String, ResultColumnMetadata>>(labels, pair)
        assertEquals(labels.hashCode(), pair.hashCode())
        assertEquals(labels.keys.toList(), pair.keys.toList())
        assertTrue(pair.hasFixedResultLabels())
        assertSame(name, pair["name"])
        assertFalse(pair.containsKey("NAME"))
        assertEquals(listOf("id"), ProjectionResultColumns(id, null).keys.toList())

        // Collision handling occurs at the task boundary, even for a copied query.
        val task = KronosAtomicQueryTask("SELECT id, name", targetType = typeOf<Any>(), resultColumns = pair)
        val conflict = ProjectionResultColumns(id, name.copy(columnLabel = "ID"))
        val failure = assertFailsWith<ConflictingResultColumnLabels> { task.copy(resultColumns = conflict) }
        assertEquals(listOf("id", "ID"), failure.labels)
    }

    /** Projection labels can be reused without changing ordinary task equality or exposing mutable input. */
    @Test
    fun fixedLabelsRetainOrderAndDescriptorIdentity() {
        val id = ResultColumnMetadata(typeOf<Int>())
        val name = ResultColumnMetadata(typeOf<String>())
        val source = linkedMapOf("id" to id, "name" to name)
        val planned = fixedResultColumns { putAll(source) }
        assertTrue(planned.hasFixedResultLabels())
        assertFalse(source.hasFixedResultLabels())
        assertEquals<Map<String, ResultColumnMetadata>>(source, planned)
        assertEquals(source.hashCode(), planned.hashCode())
        source.clear()
        assertEquals(listOf("id", "name"), planned.keys.toList())
        assertSame(id, planned["id"])
        assertSame(name, planned["name"])
    }

    /**
     * Only immutable, already-folded labels can skip collision grouping. Unicode
     * lowercasing can expand a key. Report the earliest group by declaration
     * order, even if a different group reaches a duplicate first.
     */
    @Test
    fun copiedTasksRecheckMixedAndUnicodeLabels() {
        val column = ResultColumnMetadata(typeOf<Int>())
        val planned = fixedResultColumns {
            put("id", column)
            put("name", column)
            put("name_2", column)
        }
        val task = KronosAtomicQueryTask("SELECT id, name, name_2", targetType = typeOf<Any>(), resultColumns = planned)
        assertSame(planned, task.resultColumns)
        val mixed = fixedResultColumns {
            put("\u0130", column)
            put("id", column)
            put("ID", column)
            put("i\u0307", column)
        }
        val failure = assertFailsWith<ConflictingResultColumnLabels> { task.copy(resultColumns = mixed) }
        assertEquals(listOf("\u0130", "i\u0307"), failure.labels)

        val live = planned.toMutableMap()
        val exposed = task.copy(resultColumns = live)
        live["NAME"] = column
        assertFailsWith<ConflictingResultColumnLabels> { exposed.copy() }
    }

    /** A fixed map still needs normal validation when two aliases only differ in case. */
    @Test
    fun fixedLabelsNeverBypassCollisionChecks() {
        val columns = fixedResultColumns {
            put("id", ResultColumnMetadata(typeOf<Int>()))
            put("ID", ResultColumnMetadata(typeOf<Int>()))
        }
        assertFailsWith<ConflictingResultColumnLabels> {
            KronosAtomicQueryTask("SELECT id, ID", targetType = typeOf<Any?>(), resultColumns = columns)
        }
    }
}
