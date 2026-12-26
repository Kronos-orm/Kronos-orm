package com.kotlinorm.utils

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class CommonUtilExpansionTest {
    private val wrapper = SampleMysqlJdbcWrapper.sampleMysqlJdbcWrapper

    /**
     * Expansion is explicitly requested by SQL generation. Convert primitive arrays
     * without widening numeric elements or treating a byte array as one binary value.
     */
    @Test
    fun expandedArraysPreserveElementTypes() {
        // The expected values are boxed independently of the production converter.
        assertExpansion(booleanArrayOf(true, false), listOf(true, false))
        assertExpansion(byteArrayOf(1, -2), listOf(1.toByte(), (-2).toByte()))
        assertExpansion(charArrayOf('a', '汉'), listOf('a', '汉'))
        assertExpansion(doubleArrayOf(0.5, -1.0), listOf(0.5, -1.0))
        assertExpansion(floatArrayOf(0.5f, -1f), listOf(0.5f, -1f))
        assertExpansion(intArrayOf(-1, 2), listOf(-1, 2))
        assertExpansion(longArrayOf(1L, Long.MAX_VALUE), listOf(1L, Long.MAX_VALUE))
        assertExpansion(shortArrayOf(1, -2), listOf(1.toShort(), (-2).toShort()))
        assertExpansion(arrayOf("a", null), listOf("a", null))
        assertExpansion(linkedSetOf(2, 1), listOf(2, 1))
    }

    private fun assertExpansion(value: Any, expected: List<Any?>) {
        val result = toDatabaseParameterValue(wrapper, emptyMap(), "values", value, expandAsList = true)
        assertEquals<Any?>(expected, result)
    }

    @Test
    fun scalarBinaryValuesAreNotExpandedByDefault() {
        val payload = byteArrayOf(1, 2)
        assertSame(payload, toDatabaseParameterValue(wrapper, emptyMap(), "data", payload))
        assertFailsWith<IllegalStateException> {
            toDatabaseParameterValue(wrapper, emptyMap(), "ids", "1,2", expandAsList = true)
        }
    }

    /** A scalar shortcut applies only to exact matches, including in a mixed batch row. */
    @Test
    fun expandedFieldsKeepConversionsAndFailureCoordinates() {
        val fields = mapOf("id" to Field("id", kType = typeOf<Int?>()))
        val values = listOf(1, "42", null, 1)
        val converted = toDatabaseParameterValue(wrapper, fields, "id", values, expandAsList = true)
        assertEquals<Any?>(listOf(1, 42, null, 1), converted)
        val failure = assertFailsWith<ValueMappingException> {
            toDatabaseParameterValue(
                wrapper, fields, "id", values + "invalid",
                expandAsList = true, batchIndex = 9
            )
        }
        assertEquals("id[4]", failure.valueName)
        assertEquals(9, failure.batchIndex)
    }

    /**
     * Exact Int inputs still reach user codecs. Clearing the source from the first callback
     * cannot alter the pending elements, including duplicates and nullable positions.
     */
    @Test
    fun expandedFieldsKeepTheSnapshotAndCustomCodec() {
        val id = Field("id", kType = typeOf<Int?>())
        val input = mutableListOf(2, null, 1, 2)
        val seen = mutableListOf<Int>()
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context -> context.field === id && context.direction == ValueCodecDirection.ENCODE },
            convert = { value, _ ->
                input.clear()
                val number = value as Int
                seen.add(number)
                number + 10
            }
        ))
        try {
            val result = toDatabaseParameterValue(wrapper, mapOf("id" to id), "id", input, expandAsList = true)
            assertEquals<Any?>(listOf(12, null, 11, 12), result)
            assertEquals(listOf(2, 1, 2), seen)
        } finally {
            registration.close()
        }
    }

    @Test
    fun decoratedParameterNamesResolveOnlyKnownFields() {
        val id = Field("id")
        val fields = mapOf("id" to id)
        listOf("id@1", "idList@2", "idMin", "idMax", "cursor_id@1").forEach {
            assertSame(id, fields.fieldForParameter(it))
        }
        assertNull(fields.fieldForParameter("unknownMin@1"))
        assertNull(fields.fieldForParameter("cursor_unknown"))
    }

    @Test
    fun literalFieldNamesTakePrecedenceOverDecorators() {
        val exact = Field("limit")
        val fields = mapOf("age" to Field("age"), "ageMax" to exact)
        assertSame(exact, fields.fieldForParameter("ageMax"))
        assertSame(exact, fields.fieldForParameter("ageMax@2"))
    }
}
