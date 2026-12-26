/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import kotlin.reflect.KType
import kotlin.reflect.KTypeProjection
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MapResultBindingBoundaryTest {
    private val amountInfo = StaticTypeInfo(StaticTypeRef("kotlin.Int", true))
    private val amount = Field("amount", "amount", kType = typeOf<Int?>(), typeInfo = amountInfo)
    private val declared = ResultColumnMetadata(typeOf<Int?>(), amount, columnLabel = "amount")

    /** A typed row can override the projected type without changing its storage policy. */
    @Test
    fun explicitValueTypeReplacesOnlyTheLogicalDescriptor() {
        val shape = assertNotNull(typeOf<MutableMap<String?, Long?>>().mapResultShapeOrNull())
        val rebound = assertNotNull(shape.column("total", declared))
        assertEquals(typeOf<Long?>(), rebound.type)
        assertEquals("total", rebound.columnLabel)
        assertSame(amount, rebound.field)
        assertEquals(declared.storage, rebound.storage)
        assertNull(rebound.typeInfo)
        assertSame(amountInfo, declared.typeInfo)
        assertEquals(ResultColumnMetadata(typeOf<Long?>(), columnLabel = "total"), shape.column("total", null))
        assertEquals(4L, shape.value(4L, "total"))
        assertNull(shape.value(null, "total"))
        val error = assertFailsWith<IllegalArgumentException> { shape.value(4, "total") }
        assertTrue(error.message.orEmpty().contains("total"))
    }

    /** Wildcard and Any preserve planned conversions but differ in the NULL policy. */
    @Test
    fun broadMapTargetsRetainAliasesAndEnforceNullability() {
        val star = assertNotNull(typeOf<Map<*, *>>().mapResultShapeOrNull())
        val strict = assertNotNull(typeOf<Map<String, Any>>().mapResultShapeOrNull())
        val nullable = assertNotNull(typeOf<Map<String, Any?>>().mapResultShapeOrNull())
        assertNull(star.valueType)
        assertNull(star.column("unknown", null))
        assertSame(declared, star.column("amount", declared))
        assertEquals(declared.copy(columnLabel = "total"), strict.column("total", declared))
        assertNull(star.value(null, "amount"))
        assertNull(nullable.value(null, "amount"))
        assertFailsWith<IllegalArgumentException> { strict.value(null, "amount") }
    }

    /** Cached readers survive identical targets only for fields with stable storage. */
    @Test
    fun replacingDescriptorOrUsingComputedFieldRebuildsColumnMetadata() {
        val revised = amountInfo.copy()
        assertSame(declared, declared.withTargetType(declared.type))
        val rebound = declared.withTargetType(declared.type, revised)
        assertNotSame(declared, rebound)
        assertSame(revised, rebound.typeInfo)
        val computed = object : Field("amount", "amount", kType = declared.type) {}
        val variable = declared.copy(field = computed)
        assertNotSame(variable, variable.forResultLabel("amount"))
    }

    private class CustomRow : LinkedHashMap<String, Int>()

    /** JDBC returns a label-indexed row and cannot instantiate an arbitrary declared subtype. */
    @Test
    fun unsupportedRowShapesAreRejectedBeforeBinding() {
        assertNull(typeOf<String>().mapResultShapeOrNull())
        assertFailsWith<IllegalArgumentException> { typeOf<Map<Int, String>>().mapResultShapeOrNull() }
        assertFailsWith<IllegalArgumentException> { typeOf<CustomRow>().mapResultShapeOrNull() }
        assertFailsWith<IllegalArgumentException> { typeOf<HashMap<String, Int>>().mapResultShapeOrNull() }
        val map = StaticTypeInfo(StaticTypeRef("sample.MapRow", false), containerKind = StaticContainerKind.MAP)
        assertFailsWith<IllegalArgumentException> { typeOf<Any>().mapResultShapeOrNull(map) }
        val erased = object : KType by typeOf<Map<String, Any?>>() {
            override val arguments = emptyList<KTypeProjection>()
        }
        assertFailsWith<IllegalArgumentException> { erased.mapResultShapeOrNull() }
    }
}
