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

package com.kotlinorm.utils.codec

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.ValueCodecDirection.DECODE
import com.kotlinorm.enums.ValueCodecDirection.ENCODE
import com.kotlinorm.enums.ValueCodecOrigin.DATABASE
import com.kotlinorm.enums.ValueCodecOrigin.PARAMETER
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.decodeDatabaseValue
import com.kotlinorm.utils.toDatabaseParameterValue
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Check JDBC scalar results at the registry boundary and exercise individual coercions directly. */
@OptIn(InternalKronosApi::class)
class DatabaseScalarBoundaryTest {
    /**
     * Exercise the same column metadata instance across rows and temporary registrations.
     * The decoder must retain the column label for errors and discard its old shape on copy.
     */
    @Test
    fun columnReaderCachesOnlyTheDeclaredShape() {
        val field = Field("id", "id", kType = typeOf<Int>(), typeInfo = StaticTypeInfo(StaticTypeRef("kotlin.Int", false)))
        val column = ResultColumnMetadata(typeOf<Int>(), field, columnLabel = "alias")
        assertEquals(7, decodeDatabaseValue(7L, column))
        val registration = ValueCodecRegistry.register(valueCodec(
            supports = { _, context -> context.field === field },
            convert = { _, _ -> 11 }
        ))
        try {
            assertEquals(11, decodeDatabaseValue(7L, column))
        } finally {
            registration.close()
        }
        // A stale reader for the old Int type would return an Int for a copied Long column.
        assertEquals(7, decodeDatabaseValue(7L, column))
        val wider = column.copy(type = typeOf<Long>(), typeInfo = StaticTypeInfo(StaticTypeRef("kotlin.Long", false)))
        assertEquals(7L, decodeDatabaseValue(7, wider))
        val overflow = assertFailsWith<ValueMappingException> { decodeDatabaseValue(Long.MAX_VALUE, column) }
        assertEquals("alias", overflow.valueName)
        assertFailsWith<ValueMappingException> { decodeDatabaseValue(null, column) }
    }

    /**
     * The fast parameter path must respect a registration change between batch rows.
     * A callback failure must still include the exact batch row and the failing element index.
     */
    @Test
    fun expandedBatchRetainsRowAndElementDiagnostics() {
        val wrapper = SampleMysqlJdbcWrapper.sampleMysqlJdbcWrapper
        val field = Field("id", "id", kType = typeOf<Int>())
        val fields = mapOf("id" to field)
        assertEquals(7, toDatabaseParameterValue(wrapper, fields, "id", 7, batchIndex = 0))
        val registration = ValueCodecRegistry.register(valueCodec(
            supports = { value, context -> context.field === field && value == 8 },
            convert = { _, _ -> error("rejected") }
        ))
        try {
            val failure = assertFailsWith<ValueMappingException> {
                toDatabaseParameterValue(wrapper, fields, "id", listOf(7, 8), expandAsList = true, batchIndex = 1)
            }
            assertEquals(1, failure.batchIndex)
            assertEquals("id[1]", failure.valueName)
        } finally {
            registration.close()
        }
        assertEquals(8, toDatabaseParameterValue(wrapper, fields, "id", 8, batchIndex = 2))
    }


    /**
     * Factory-generated integer fields can be passed unchanged in both directions, but matching
     * callbacks must still see later rows of the same batch when registered between iterations.
     */
    @Test
    fun exactScalarsObserveCodecRegistrationBetweenRows() {
        val type = typeOf<Int>()
        val read = ValueConversionRequest(7, DECODE, DATABASE, type)
        val write = ValueConversionRequest(7, ENCODE, PARAMETER, type, sourceType = type, batchIndex = 0)
        assertEquals(7, ValueCodecRegistry.convert(read))
        assertEquals(7, ValueCodecRegistry.convert(write))
        val registration = ValueCodecRegistry.register(valueCodec(
            supports = { value, context -> value == 7 && context.targetType == type },
            convert = { _, context -> if (context.direction == DECODE) 8 else 9 }
        ))
        try {
            assertEquals(8, ValueCodecRegistry.convert(read))
            assertEquals(9, ValueCodecRegistry.convert(write.copy(batchIndex = 1)))
        } finally {
            registration.close()
        }
        // The unchanged requests must return to the ordinary scalar contract after closing the handle.
        assertEquals(7, ValueCodecRegistry.convert(read))
        assertEquals(7, ValueCodecRegistry.convert(write.copy(batchIndex = 2)))
    }

    /**
     * JDBC integer widths can differ from the logical declaration. Normalization must accept the exact
     * endpoints and preserve the original request context when the next larger value would truncate.
     */
    @Test
    fun integerWidthNormalizationRetainsOverflowDiagnostics() {
        val request = ValueConversionRequest(
            Int.MIN_VALUE.toLong(), DECODE, DATABASE, typeOf<Int?>(),
            field = Field("order_id", "orderId"), strict = true, valueName = "id_alias"
        )
        assertEquals(Int.MIN_VALUE, ValueCodecRegistry.convert(request))
        assertEquals(Int.MAX_VALUE, ValueCodecRegistry.convert(request.copy(value = Int.MAX_VALUE.toLong())))
        assertEquals(7L, ValueCodecRegistry.convert(request.copy(value = 7, targetType = typeOf<Long>())))
        // Reject the first value outside either endpoint through the ordinary contextual failure path.
        for (value in listOf(Int.MIN_VALUE.toLong() - 1, Int.MAX_VALUE.toLong() + 1)) {
            val failure = assertFailsWith<ValueMappingException> { ValueCodecRegistry.convert(request.copy(value = value)) }
            assertEquals("orderId", failure.fieldName)
            assertEquals("order_id", failure.columnName)
            assertEquals("id_alias", failure.valueName)
        }
    }

    @Test
    fun exactBooleanStillUsesTheRequestedPhysicalShape() {
        val logical = ValueConversionRequest(true, ENCODE, PARAMETER, typeOf<Boolean>())
        assertEquals(true, ValueCodecRegistry.convert(logical))
        assertEquals(1, ValueCodecRegistry.convert(logical.copy(physicalTargetType = typeOf<Int>())))
    }

    /** A field subclass may change storage policy after request construction. Always recheck that policy. */
    @Test
    fun mutableFieldStorageIsValidatedEvenForAnExactScalar() {
        var serialized = false
        val field = object : Field("name", "name") {
            override val serializable: Boolean get() = serialized
        }
        val request = ValueConversionRequest("value", DECODE, DATABASE, typeOf<String>(), field = field)
        serialized = true
        assertFailsWith<IllegalArgumentException> { ValueCodecRegistry.convert(request) }
    }

    private fun read(value: Any, target: KType, strict: Boolean = true): Any {
        val request = ValueConversionRequest(value, DECODE, DATABASE, target, strict = strict)
        val context = request.context()
        assertTrue(BasicValueCodec.supports(value, request, context), "$value to $target")
        return BasicValueCodec.convert(value, request, context, null)
    }

    /** Exact JDBC numbers reject fractional input, while coercing reads truncate toward zero. */
    @Test
    fun integerWidthsDistinguishFractionalAndOutOfRangeInputs() {
        val targets = listOf(
            Triple(typeOf<Byte>(), 7.toByte(), Byte.MAX_VALUE.toLong()),
            Triple(typeOf<Short>(), 7.toShort(), Short.MAX_VALUE.toLong()),
            Triple(typeOf<Int>(), 7, Int.MAX_VALUE.toLong()),
            Triple(typeOf<Long>(), 7L, Long.MAX_VALUE)
        )
        for ((target, expected, maximum) in targets) {
            assertEquals(expected, read(BigDecimal("7.00"), target))
            assertEquals(expected, read(BigDecimal("7.99"), target, strict = false))
            assertFailsWith<ArithmeticException> { read(BigDecimal("7.01"), target) }
            // Use a decimal so Long.MAX_VALUE + 1 cannot overflow before reaching the codec.
            val overflow = BigDecimal.valueOf(maximum).add(BigDecimal.ONE)
            assertFailsWith<ArithmeticException> { read(overflow, target) }
            assertFailsWith<ArithmeticException> { read(overflow, target, strict = false) }
        }
    }

    @Test
    fun finiteDecimalsMustNotOverflowToInfinity() {
        for (strict in listOf(false, true)) {
            assertEquals(1.25f, read(BigDecimal("1.25"), typeOf<Float>(), strict))
            assertEquals(1.25, read(BigDecimal("1.25"), typeOf<Double>(), strict))
            assertFailsWith<ArithmeticException> { read(BigDecimal("1E40"), typeOf<Float>(), strict) }
            assertFailsWith<ArithmeticException> { read(BigDecimal("1E400"), typeOf<Double>(), strict) }
        }
    }

    @Test
    fun numericCharacterBoundsIncludeBothEnds() {
        assertEquals(Char.MIN_VALUE, read(BigInteger.ZERO, typeOf<Char>(), false))
        assertEquals(Char.MAX_VALUE, read(BigDecimal("65535"), typeOf<Char>(), false))
        for (code in listOf(-1, 65536)) {
            assertFailsWith<IllegalArgumentException> { read(BigDecimal(code), typeOf<Char>(), false) }
        }
    }

    @Test
    fun exactDecimalAndIntegerAdaptersPreserveLargeValues() {
        val large = BigInteger("9223372036854775809")
        assertEquals(BigDecimal(large), read(large, typeOf<BigDecimal>()))
        assertEquals(large, read(BigDecimal(large), typeOf<BigInteger>()))
        assertEquals(BigInteger.TEN, read(10.0, typeOf<BigInteger>()))
        assertFailsWith<ArithmeticException> { read(10.25, typeOf<BigInteger>()) }
        assertEquals(BigInteger.TEN, read(AtomicLong(10), typeOf<BigInteger>()))
        assertEquals(BigDecimal.TEN, read(AtomicLong(10), typeOf<BigDecimal>()))
    }

    @Test
    fun coercingBigNumbersAcceptBooleanAndNumericInputs() {
        for (flag in listOf(false, true)) {
            assertEquals(if (flag) BigInteger.ONE else BigInteger.ZERO, read(flag, typeOf<BigInteger>(), false))
            assertEquals(if (flag) BigDecimal.ONE else BigDecimal.ZERO, read(flag, typeOf<BigDecimal>(), false))
        }
        assertEquals(BigDecimal.TEN, read(BigInteger.TEN, typeOf<BigDecimal>(), false))
        assertEquals(BigDecimal("1.5"), read(1.5, typeOf<BigDecimal>(), false))
        assertEquals(BigInteger.TEN, read(10.99, typeOf<BigInteger>(), false))
        assertEquals(BigInteger.TEN, read(10L, typeOf<BigInteger>(), false))
    }

    /** Only exact 0 and 1 in known JDBC representations are eligible for strict Oracle BIT reads. */
    @Test
    fun strictOracleBitRejectsTruthyNonBinaryValues() {
        val field = Field("flag", type = KColumnType.BIT, kType = typeOf<Boolean>())
        val request = ValueConversionRequest(null, DECODE, DATABASE, typeOf<Boolean>(), field = field,
            dialect = SqlDialect.Oracle, strict = true)
        val context = request.context()
        val pairs = listOf(
            BigInteger.ZERO to BigInteger.ONE, BigDecimal("0.00") to BigDecimal("1.00"),
            0.toByte() to 1.toByte(), 0.toShort() to 1.toShort(), 0 to 1, 0L to 1L, -0.0f to 1f, 0.0 to 1.0
        )
        for ((zero, one) in pairs) {
            for ((value, expected) in listOf(zero to false, one to true)) {
                val input = request.copy(value = value)
                assertTrue(BasicValueCodec.supports(value, input, context))
                assertEquals(expected, BasicValueCodec.convert(value, input, context, null))
            }
        }
        // Reject fractions, non-finite values and unrecognized Number implementations before conversion.
        for (value in listOf(BigInteger.TEN, BigDecimal("0.1"), 2, -1L, Float.NaN, 1.01, AtomicLong(1))) {
            assertFalse(BasicValueCodec.supports(value, request.copy(value = value), context))
        }
    }
}
