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

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.ValueCodecDirection.DECODE
import com.kotlinorm.enums.ValueCodecOrigin.DATABASE
import com.kotlinorm.syntax.render.SqlDialect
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

/** Exercise the built-in adapter in isolation so registry pass-through cannot hide a lost conversion. */
class DatabaseScalarBoundaryTest {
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
