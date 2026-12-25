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

import com.kotlinorm.enums.ValueCodecDirection.DECODE
import com.kotlinorm.enums.ValueCodecDirection.ENCODE
import com.kotlinorm.enums.ValueCodecOrigin.DATABASE
import com.kotlinorm.enums.ValueCodecOrigin.PARAMETER
import java.sql.Timestamp
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/** Deterministic temporal boundaries without changing the process clock, zone or default format. */
class TemporalBridgeBoundaryTest {
    private val unusedFormat = lazy<DateTimeFormatter> { error("Native temporal values must not be parsed") }
    private val epoch = Instant.fromEpochMilliseconds(0)

    private fun decode(value: Any, target: KType): ValueConversionRequest =
        ValueConversionRequest(value, DECODE, DATABASE, target, timeZone = "Asia/Tokyo", strict = false)

    private fun portable(request: ValueConversionRequest): Any {
        val value = requireNotNull(request.value)
        val context = request.context()
        assertTrue(PortableTemporalValueCodec.supports(value, request, context), "$value to ${request.targetType}")
        return PortableTemporalValueCodec.convert(value, request, context, null)
    }

    @Test
    fun epochMillisecondsKeepTheSignAndUseTheRequestedZone() {
        for (value in listOf<Number>((-1).toByte(), (-1).toShort(), -1, -1L, -1f, -1.0)) {
            assertEquals(Instant.fromEpochMilliseconds(-1), portable(decode(value, typeOf<Instant>())))
            assertEquals(LocalTime(8, 59, 59, 999_000_000), portable(decode(value, typeOf<LocalTime>())))
        }
        assertEquals(0L, portable(decode(epoch, typeOf<Long>())))
        assertEquals(LocalDateTime(1970, 1, 1, 9, 0), portable(decode(epoch, typeOf<LocalDateTime>())))
    }

    /** Use the same zone for logical reads and physical writes so both paths agree at midnight. */
    @Test
    fun partialTemporalInputsUseEpochDayAndMidnightAnchors() {
        val date = LocalDate(1970, 1, 1)
        val time = LocalTime(9, 0)
        assertEquals(-32_400_000L, portable(decode(date, typeOf<Long>())))
        assertEquals(0L, portable(decode(time, typeOf<Long>())))
        assertEquals(epoch, portable(decode(time, typeOf<Instant>())))
        val write = ValueConversionRequest(date, ENCODE, PARAMETER, typeOf<LocalDate>(),
            physicalTargetType = typeOf<Long>(), timeZone = "Asia/Tokyo", strict = true)
        assertEquals(-32_400_000L, portable(write))
    }

    @Test
    fun strictAndAssignableValuesDoNotSelectImplicitTemporalConversion() {
        val strict = decode(0L, typeOf<Instant>()).copy(strict = true)
        val assigned = decode(epoch, typeOf<Instant>())
        val unrelated = decode(epoch, typeOf<Int>())
        val objectValue = decode(Any(), typeOf<LocalTime>())
        for (request in listOf(strict, assigned, unrelated, objectValue)) {
            assertFalse(PortableTemporalValueCodec.supports(requireNotNull(request.value), request, request.context()))
        }
    }

    /** Verify negative instants across offsets. Only java.util.Date loses precision below milliseconds. */
    @Test
    fun jvmInstantSourcesPreserveNanosecondsRegardlessOfTheirOffsets() {
        val moment = java.time.Instant.ofEpochSecond(-1, 987_654_321)
        val expected = Instant.fromEpochSeconds(-1, 987_654_321)
        val zone = ZoneOffset.ofHours(-4)
        for (value in listOf(moment, moment.atOffset(zone), moment.atZone(zone), expected)) {
            assertEquals(expected, value.toPortableJvmTemporal())
        }
        assertEquals(moment, expected.toJvmTemporalRepresentation())
        assertEquals(Instant.fromEpochMilliseconds(-13), java.util.Date(-13).toPortableJvmTemporal())
    }

    /** SQL Timestamp carries both an epoch and a JDBC wall clock. Check each path independently. */
    @Test
    fun timestampModesAndLocalAdaptersPreserveSubseconds() {
        val local = java.time.LocalDateTime.of(2024, 2, 29, 12, 30, 8, 987_654_321)
        val stamp = Timestamp.valueOf(local)
        val moment = stamp.toInstant()
        assertEquals(Instant.fromEpochSeconds(moment.epochSecond, moment.nano), stamp.toPortableJvmTemporal(true))
        assertEquals(LocalDateTime(2024, 2, 29, 12, 30, 8, 987_654_321), stamp.toPortableJvmTemporal())
        // The local path needs no zone conversion, including for individual date and time values.
        for (value in listOf(local, local.toLocalDate(), local.toLocalTime())) {
            assertEquals(value, value.toPortableJvmTemporal().toJvmTemporalRepresentation())
        }
        assertFailsWith<IllegalStateException> { 1L.toJvmTemporalRepresentation() }
        assertFailsWith<IllegalStateException> { 1L.toPortableJvmTemporal() }
    }

    /** JDBC date and time targets discard opposite components without consulting a text formatter. */
    @Test
    fun jdbcDateAndTimeConversionsRespectWallClockComponents() {
        val date = java.time.LocalDate.of(2024, 2, 29)
        val time = java.time.LocalTime.of(13, 14, 15)
        val local = date.atTime(time)
        assertEquals(java.sql.Date.valueOf(date),
            convertTemporalValue(local, typeOf<java.sql.Date>(), ZoneOffset.UTC, unusedFormat))
        assertEquals(java.sql.Time.valueOf(time),
            convertTemporalValue(local, typeOf<java.sql.Time>(), ZoneOffset.UTC, unusedFormat))
        assertEquals(date, convertTemporalValue(date, typeOf<java.time.LocalDate>(), ZoneOffset.UTC, unusedFormat))
        assertEquals(time, convertTemporalValue(time, typeOf<java.time.LocalTime>(), ZoneOffset.UTC, unusedFormat))
    }
}
