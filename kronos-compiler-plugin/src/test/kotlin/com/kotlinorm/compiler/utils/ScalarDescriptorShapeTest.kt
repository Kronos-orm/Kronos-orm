/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.compiler.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScalarDescriptorShapeTest {
    private val number = "kotlin.Number" to null
    private val comparable = "kotlin.Comparable" to "kotlin.Long"
    private val serializable = "java.io.Serializable" to null

    private fun shape(key: String, vararg parents: Pair<String, String?>) =
        scalarDescriptorShape(key, parents.toList()) { actual, name, argument ->
            actual.first == name && actual.second == argument
        }

    /** Only an exact ordered parent list with the declared scalar argument can be shared. */
    @Test
    fun rejectsChangesToTypeIdentityAndInheritance() {
        assertEquals(ScalarDescriptorShape.COMMON, shape("kotlin.Long", number, comparable))
        assertEquals(ScalarDescriptorShape.SERIALIZABLE, shape("kotlin.Long", number, comparable, serializable))
        assertNull(shape("example.Long", number, comparable))
        assertNull(shape("kotlin.Int", number, comparable))
        assertNull(shape("kotlin.Long", comparable, number))
        assertNull(shape("kotlin.Long", number))
        assertNull(shape("kotlin.Long", number, comparable, serializable, serializable))
        assertNull(shape("kotlin.Long", number, comparable, "example.Extra" to null))
        assertNull(shape("kotlin.Long", number, "kotlin.Comparable" to null))
        assertNull(shape("kotlin.String", "kotlin.Comparable" to "kotlin.String"))
    }
}
