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

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.enums.DBType
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.utils.JdbcColumnDecoder
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.decodeDatabaseValue
import com.kotlinorm.utils.decodeJdbcValue
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Date
import java.sql.Time
import java.sql.Timestamp
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.SimpleTimeZone
import java.util.TimeZone
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Column plans reuse declarations. Each read must still honor the current runtime policy. */
@OptIn(InternalKronosApi::class)
class JdbcColumnReaderTest {
    private inline fun <reified T> direct(value: Any): Any? {
        val reader = ResultColumnMetadata(typeOf<T>()).scalarReader()
        return ValueCodecRegistry.readColumn(reader, value) { conversion ->
            ValueCodecRegistry.normalizeColumn(conversion, value) { error("Unexpected diagnostic request") }
        }
    }

    /** Mixed columns share one reader implementation but must retain exact per-column types. */
    @Test
    fun exactScalarDispatchKeepsIntegerAndDecimalTargetBounds() {
        val bytes = byteArrayOf(1, 2)
        assertSame(bytes, direct<ByteArray>(bytes))
        assertEquals("label", direct<String?>("label"))
        assertEquals(7, direct<Int>(7L))
        assertEquals(8L, direct<Long>(8))
        assertEquals(null, direct<Int>(Long.MAX_VALUE))
        assertEquals(null, direct<String>(123))
        // Decimal conversions require full dispatch unless the physical class matches.
        assertEquals(null, direct<BigDecimal>(BigInteger.ONE))
        assertEquals(null, direct<BigInteger>(BigDecimal.ONE))
    }

    @Test
    fun exactDecimalAndLocalValuesRetainIdentityAndPrecision() {
        val decimal = BigDecimal("123456789.000000000100")
        val integer = BigInteger("9223372036854775808")
        val time = LocalDateTime.of(2026, 4, 17, 12, 31, 2, 123456789)
        assertSame(decimal, direct<BigDecimal?>(decimal))
        assertSame(integer, direct<BigInteger>(integer))
        assertSame(time, direct<LocalDateTime>(time))
    }

    /**
     * SQL values already express local date and time. Keep their wall-clock components and nanos
     * regardless of the configured zone, and preserve strict rejection when policy changes mid-result.
     */
    @Test
    fun localConversionsObserveChangesBetweenRows() = withReadPolicy {
        val column = ResultColumnMetadata(typeOf<LocalDateTime?>())
        val timestamp = Timestamp.valueOf("2025-04-17 12:30:55.123456789")
        assertEquals(timestamp.toLocalDateTime(), direct<LocalDateTime?>(timestamp))
        assertEquals(timestamp.toLocalDateTime(), decodeDatabaseValue(timestamp, column))
        assertEquals(LocalDate.of(2024, 2, 29), direct<LocalDate>(Date.valueOf("2024-02-29")))
        assertEquals(LocalTime.of(23, 59, 58), direct<LocalTime?>(Time.valueOf("23:59:58")))
        assertEquals(true, direct<Boolean>(-2))
        assertEquals(false, direct<Boolean?>(0L))

        // Reuse the same metadata. Strict reads accept exact values but reject temporal coercion.
        Kronos.codec.mode = CodecMode.STRICT
        assertFailsWith<ValueMappingException> { decodeDatabaseValue(timestamp, column) }
        val exact = timestamp.toLocalDateTime()
        assertSame(exact, decodeDatabaseValue(exact, column))
        val flag = ResultColumnMetadata(typeOf<Boolean>())
        assertFailsWith<ValueMappingException> { decodeDatabaseValue(1, flag) }
    }

    /**
     * A cached temporal reader must yield to a newly installed codec. After close an invalid zone
     * must retain the codec cause, field details and the explicit result label.
     */
    @Test
    fun dynamicRegistrationAndZoneFailuresUseTheCurrentColumn() = withReadPolicy {
        val field = Field("event_date", "eventDate", kType = typeOf<LocalDate>())
        val column = ResultColumnMetadata(typeOf<LocalDate>(), field, columnLabel = "source")
        val day = Date.valueOf("2025-02-12")
        assertEquals(day.toLocalDate(), decodeDatabaseValue(day, column))
        val custom = LocalDate.of(2020, 1, 1)
        val registration = ValueCodecRegistry.register(valueCodec(
            supports = { _, context -> context.field === field },
            convert = { _, _ -> custom }
        ))
        try {
            Kronos.timeZone = "Unknown/Invalid"
            assertSame(custom, decodeDatabaseValue(day, column))
        } finally {
            registration.close()
        }
        // A failed built-in conversion must not be retried as a second registry request.
        val failure = assertFailsWith<ValueMappingException> { decodeDatabaseValue(day, column, valueName = "alias") }
        assertTrue(failure.cause is DateTimeException)
        assertEquals("event_date", failure.columnName)
        assertEquals("eventDate", failure.fieldName)
        assertEquals("alias", failure.valueName)
    }

    /**
     * A forwarding type can alter registrations while its static descriptor is being built.
     * An empty registry before that lookup must never suppress the callback for the current row.
     */
    @Test
    fun forwardingTypeCanInstallACodecDuringResolution() {
        var installed: AutoCloseable? = null
        val type = object : KType by typeOf<String>() {
            override val isMarkedNullable: Boolean
                get() {
                    if (installed == null) {
                        installed = ValueCodecRegistry.register(valueCodec(
                            supports = { value, _ -> value == "raw" },
                            convert = { _, _ -> "custom" }
                        ))
                    }
                    return false
                }
        }
        try {
            // Even a compiler-provided descriptor needs the forwarding type's current nullability.
            val info = StaticTypeInfo(StaticTypeRef("kotlin.String", false))
            assertEquals("custom", decodeDatabaseValue("raw", ResultColumnMetadata(type, typeInfo = info)))
        } finally {
            installed?.close()
        }
    }

    @Test
    fun driverSubclassInvokesItsConversionExactlyOnce() = withReadPolicy {
        var calls = 0
        val day = object : Date(0L) {
            override fun toLocalDate(): LocalDate = LocalDate.of(2026, 1, ++calls)
        }
        assertEquals(LocalDate.of(2026, 1, 1), decodeDatabaseValue(day, ResultColumnMetadata(typeOf<LocalDate>())))
        assertEquals(1, calls)
    }

    /**
     * A reader accepting one value says nothing about the next physical representation.
     * Reuse the same nullable declaration across an exact read, conversion, SQL NULL,
     * and a strict rejection to check the per-row JDBC policy and its diagnostic alias.
     */
    @Test
    fun jdbcNormalizationAndExactReadsObservePerRowPolicy() = withReadPolicy {
        val column = ResultColumnMetadata(typeOf<Boolean?>(), columnLabel = "enabled")
        assertEquals(true, decodeJdbcValue(true, column, DBType.H2))
        assertEquals(false, decodeJdbcValue(0, column, DBType.H2))
        assertEquals(null, decodeJdbcValue(null, column, DBType.H2))

        // Strictness can change between two values of the same physical column.
        Kronos.codec.mode = CodecMode.STRICT
        assertEquals(false, decodeJdbcValue(false, column, DBType.H2))
        val error = assertFailsWith<ValueMappingException> { decodeJdbcValue(1, column, DBType.H2) }
        assertEquals("enabled", error.valueName)
    }

    /**
     * Compare to the driver object's own conversion on both sides of the Unix epoch and DST.
     * Use fresh objects for the decoder so calling the reference method cannot cache its calendar.
     */
    @Test
    fun wallClockMatchesJdbcAcrossZoneChangesAndGregorianCutover() = withReadPolicy {
        val original = TimeZone.getDefault()
        val date = JdbcColumnDecoder(ResultColumnMetadata(typeOf<LocalDate?>()))
        val stamp = JdbcColumnDecoder(ResultColumnMetadata(typeOf<LocalDateTime?>()))
        try {
            for (zone in listOf("UTC", "America/New_York", "Asia/Kathmandu")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                for (text in listOf(
                    "1500-03-01 00:00:00.012345678", "1969-12-31 23:59:59.999999999",
                    "2024-03-10 02:30:00.001200300", "2024-11-03 01:30:00.000000001",
                    "9999-12-31 23:59:59.123456789"
                )) {
                    val expected = Timestamp.valueOf(text).toLocalDateTime()
                    assertEquals(expected, stamp.decode(Timestamp.valueOf(text), DBType.Postgres))
                    val day = text.substringBefore(' ')
                    assertEquals(Date.valueOf(day).toLocalDate(), date.decode(Date.valueOf(day), DBType.Postgres))
                }
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    /**
     * Getters can change the default zone between cells. A non-platform implementation
     * and a sub-minute offset must still have the exact wall time reported by JDBC.
     * Use pgjdbc's infinity sentinel values to exercise the JDK calendar fallback.
     */
    @Test
    fun timestampFollowsLiveDefaultZoneAndPreservesInfinitySentinels() = withReadPolicy {
        val original = TimeZone.getDefault()
        val stamp = JdbcColumnDecoder(ResultColumnMetadata(typeOf<LocalDateTime?>()))
        try {
            val zones = listOf(TimeZone.getTimeZone("UTC"), SimpleTimeZone(19_425_000, "custom"), original)
            for (zone in zones) {
                TimeZone.setDefault(zone)
                for (millis in listOf(1_702_345_678_123L, 9_223_372_036_825_200_000L, -9_223_372_036_832_400_000L)) {
                    val expected = Timestamp(millis).toLocalDateTime()
                    assertEquals(expected, stamp.decode(Timestamp(millis), DBType.Postgres))
                }
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    /**
     * A prepared column cannot freeze the JVM conversion policy or bypass a new custom codec.
     * Keep the alias on failures, including invalid application timezone settings.
     */
    @Test
    fun preparedTimestampObservesRegistrationsAndModeChanges() = withReadPolicy {
        val column = JdbcColumnDecoder(ResultColumnMetadata(typeOf<LocalDateTime?>(), columnLabel = "created"))
        val raw = Timestamp.valueOf("2024-02-29 17:30:00.123456789")
        val custom = LocalDateTime.of(2000, 1, 1, 0, 0)
        assertEquals(null, column.decode(null, DBType.Postgres))
        assertEquals(raw.toLocalDateTime(), column.decode(raw, DBType.Postgres))
        val registration = ValueCodecRegistry.register(valueCodec(
            supports = { value, _ -> value === raw },
            convert = { _, _ -> custom }
        ))
        try {
            assertEquals(custom, column.decode(raw, DBType.Postgres))
            Kronos.codec.mode = CodecMode.CUSTOM_ONLY
            assertEquals(custom, column.decode(raw, DBType.Postgres))
            Kronos.codec.mode = CodecMode.DISABLED
            assertFailsWith<ValueMappingException> { column.decode(raw, DBType.Postgres) }
        } finally {
            registration.close()
        }
        Kronos.codec.mode = CodecMode.STRICT
        assertFailsWith<ValueMappingException> { column.decode(raw, DBType.Postgres) }
        Kronos.codec.mode = CodecMode.AUTO
        Kronos.timeZone = "Unknown/Invalid"
        val error = assertFailsWith<ValueMappingException> { column.decode(raw, DBType.Postgres) }
        assertEquals("created", error.valueName)
    }

    /**
     * The driver's runtime representation can vary between rows. Warming a column
     * with an exact Integer must not bypass width checks, nulls or a later custom codec.
     */
    @Test
    fun exactCursorReadRetainsWidthChecksAndLiveCodecSelection() = withReadPolicy {
        val column = JdbcColumnDecoder(ResultColumnMetadata(typeOf<Int?>(), columnLabel = "item_id"))
        fun read(value: Any?) = column.decode(value, DBType.Postgres)
        assertEquals(1, read(1))
        assertEquals(2, read(2))
        assertEquals(null, read(null))
        assertEquals(3, read(3L))
        val error = assertFailsWith<ValueMappingException> { read(Long.MAX_VALUE) }
        assertEquals("item_id", error.valueName)
        val registration = ValueCodecRegistry.register(valueCodec(
            supports = { value, _ -> value == 4 },
            convert = { _, _ -> 40 }
        ))
        try {
            assertEquals(40, read(4))
            Kronos.codec.mode = CodecMode.CUSTOM_ONLY
            assertEquals(40, read(4))
            Kronos.codec.mode = CodecMode.DISABLED
            assertEquals(4, read(4))
        } finally {
            registration.close()
        }
        Kronos.codec.mode = CodecMode.STRICT
        assertEquals(4, read(4))
    }

    /** Keep test policy changes local even when an assertion fails. */
    private fun withReadPolicy(block: () -> Unit) {
        val originalMode = Kronos.codec.mode
        val zone = Kronos.timeZone
        try {
            Kronos.codec.mode = CodecMode.AUTO
            Kronos.timeZone = "Asia/Tokyo"
            block()
        } finally {
            Kronos.codec.mode = originalMode
            Kronos.timeZone = zone
        }
    }
}
