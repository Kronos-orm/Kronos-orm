/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.KronosAtomicQueryTask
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
