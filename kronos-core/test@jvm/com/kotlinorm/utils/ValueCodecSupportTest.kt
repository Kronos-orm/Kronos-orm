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

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.codec.DatabaseScalarReader
import com.kotlinorm.utils.codec.databaseScalarReader
import com.kotlinorm.utils.codec.accepts
import com.kotlinorm.utils.codec.isBindableScalar
import com.kotlinorm.utils.codec.isConcreteEnumType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class CodecSupportEntity : KPojo

class ValueCodecSupportTest {
    /** Reused type information never grants another target the first column's conversions. */
    @Test
    fun sharedDeclarationStillChecksTargetAndDirection() {
        val type = typeOf<Int?>()
        val info = StaticTypeInfo(StaticTypeRef("kotlin.Int", true))
        val field = Field("quantity", kType = type, typeInfo = info)
        val binding = databaseScalarReader(type, field, info, false)
        assertNull(binding.read(23L))
        assertEquals(23, databaseScalarReader(type, field.copy(name = "items"), info, true).read(23L))
        assertNull(databaseScalarReader(type, field, info, true).read(Long.MAX_VALUE))

        // A descriptor alone cannot certify the Kotlin type or override an extension.
        val other = databaseScalarReader(typeOf<String>(), null, info, true)
        assertEquals("ok", other.read("ok"))
        assertNull(other.read(23))
        val custom = object : Field("custom", kType = type, typeInfo = info) {}
        assertSame(DatabaseScalarReader.NONE, databaseScalarReader(type, custom, info, true))
        assertSame(binding, databaseScalarReader(type, field, info, false))
        assertNull(info.copy().scalarReaders)
    }

    private enum class Status {
        READY
    }

    @Test
    fun `runtime validation preserves nested map iterable and array KTypes`() {
        val nestedMapType = typeOf<Map<String, List<Int?>>>()

        assertTrue(nestedMapType.accepts(mapOf("items" to listOf(1, null))))
        assertFalse(nestedMapType.accepts(mapOf(1 to listOf(1))))
        assertFalse(nestedMapType.accepts(mapOf("items" to listOf("1"))))
        assertTrue(typeOf<Map<*, *>>().accepts(mapOf(1 to "raw")))

        assertTrue(typeOf<List<String?>>().accepts(listOf("value", null)))
        assertFalse(typeOf<List<String>>().accepts(listOf("value", null)))
        assertTrue(typeOf<List<*>>().accepts(listOf(1, "raw")))

        assertTrue(typeOf<Array<String?>>().accepts(arrayOf("value", null)))
        assertFalse(typeOf<Array<String>>().accepts(arrayOf("value", null)))
        assertTrue(typeOf<Array<*>>().accepts(arrayOf<Any>(1, "raw")))
    }

    @Test
    fun `declared generic source requires descriptor relation after runtime validation`() {
        val sourceInfo = StaticTypeInfo(
            StaticTypeRef("test.ListOfString", false),
            directSupertypes = listOf(StaticTypeRef("test.ListOfCharSequence", false))
        )
        val targetInfo = StaticTypeInfo(StaticTypeRef("test.ListOfCharSequence", false))

        assertTrue(
            typeOf<List<CharSequence>>().accepts(
                listOf("value"),
                typeOf<List<String>>(),
                sourceInfo,
                targetInfo
            )
        )
        assertFalse(
            typeOf<List<String>>().accepts(
                listOf("value"),
                typeOf<List<Any>>(),
                null,
                null
            )
        )
        assertFalse(typeOf<List<CharSequence>>().accepts(listOf("value"), typeOf<List<String>>(), null, null))
        assertFalse(typeOf<String>().accepts(1))
    }

    @Test
    fun `database binding rejects logical containers while retaining binary scalars`() {
        val rejected = listOf<Any>(
            CodecSupportEntity(),
            listOf(1),
            mapOf("id" to 1),
            sequenceOf(1),
            Status.READY,
            Unit,
            arrayOf(1),
            booleanArrayOf(true),
            charArrayOf('a'),
            doubleArrayOf(1.0),
            floatArrayOf(1F),
            intArrayOf(1),
            longArrayOf(1L),
            shortArrayOf(1)
        )

        rejected.forEach { value -> assertFalse(value.isBindableScalar()) }
        assertTrue(byteArrayOf(1).isBindableScalar())
        assertTrue("value".isBindableScalar())
    }

    @Test
    fun `enum recognition uses compiler-generated descriptor metadata`() {
        assertTrue(
            StaticTypeInfo(
                StaticTypeRef("example.Status", false),
                enumKey = "example.Status"
            ).isConcreteEnumType()
        )
        assertFalse(StaticTypeInfo(StaticTypeRef("example.Status", false)).isConcreteEnumType())
    }
}
