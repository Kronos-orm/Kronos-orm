/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kotlinorm.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class GeneratedTypeListTest {
    /** A descriptor list is a structural value and cannot expose a mutable backing array. */
    @Test
    fun snapshotsDescriptorArguments() {
        val source = arrayOf(StaticTypeVariance.OUT, StaticTypeVariance.IN)
        val values = generatedTypeList(*source)
        source[0] = StaticTypeVariance.STAR
        assertEquals(listOf(StaticTypeVariance.OUT, StaticTypeVariance.IN), values)
        assertFalse(values is MutableList<*>)
        assertFalse(generatedTypeList(StaticTypeVariance.STAR) is MutableList<*>)
        assertEquals(emptyList(), generatedTypeList<StaticTypeVariance>())
    }

    /**
     * Reused roots differ by nullability and parent layout. The Comparable argument
     * always names the non-null scalar, and neither level may leak a mutable list.
     */
    @Test
    fun scalarGraphsPreserveTheCompleteParentList() {
        val numbers = listOf("Byte", "Short", "Int", "Long", "Float", "Double")
        for (name in numbers + listOf("Boolean", "Char", "String")) {
            val key = "kotlin.$name"
            val value = StaticTypeRef(key, false)
            val comparable = StaticTypeRef("kotlin.Comparable", false,
                listOf(StaticTypeArgument(StaticTypeVariance.INVARIANT, value)))
            for (serializable in listOf(false, true)) {
                val parents = buildList {
                    if (name in numbers) add(StaticTypeRef("kotlin.Number", false))
                    add(comparable)
                    if (name == "String") add(StaticTypeRef("kotlin.CharSequence", false))
                    if (serializable) add(StaticTypeRef("java.io.Serializable", false))
                }
                for (nullable in listOf(false, true)) {
                    val info = generatedScalarTypeInfo(key, nullable, serializable)
                    assertEquals(StaticTypeInfo(value.copy(nullable = nullable), parents), info)
                    assertSame(info, generatedScalarTypeInfo(key, nullable, serializable))
                    assertFalse(info.directSupertypes is MutableList<*>)
                    assertFalse(info.directSupertypes.single { it.key == comparable.key }.arguments is MutableList<*>)
                }
            }
        }
        assertFailsWith<IllegalStateException> { generatedScalarTypeInfo("example.Long", false, true) }
    }
}
