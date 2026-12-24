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
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.toDatabaseParameterValue
import com.kotlinorm.utils.toDatabaseValue
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Exercise the actual field binding entry points across changing dialect and extension policies. */
class JdbcParameterBindingTest {
    private val mysql = SampleMysqlJdbcWrapper.sampleMysqlJdbcWrapper
    private val eventTime = LocalDateTime.of(2026, 7, 24, 15, 6, 42, 987654321)

    private inline fun <reified T> bindExact(value: T): Any? =
        toDatabaseValue(mysql, Field("v", "v", kType = typeOf<T>()), value)

    /**
     * PostgreSQL requests a JDBC timestamp for DATETIME even when the input already
     * has the declared local type. Verify nanoseconds, custom conversion precedence
     * and restoration of the direct path after the registration closes.
     */
    @Test
    fun timestampBindingHonorsCurrentCodec() {
        val postgres = SamplePostgresJdbcWrapper()
        val field = Field("event", "event", KColumnType.DATETIME, kType = typeOf<LocalDateTime?>())
        assertEquals(Timestamp.valueOf(eventTime), field.directDatabaseParameter(eventTime, typeOf<Timestamp>()))
        val shifted = Timestamp.valueOf(eventTime.plusDays(1))
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context -> context.field === field },
            convert = { _, _ -> shifted }
        ))
        try {
            // A warmed physical conversion must not shadow the new registration.
            assertEquals(shifted, toDatabaseValue(postgres, field, eventTime))
        } finally {
            registration.close()
        }
        assertEquals(Timestamp.valueOf(eventTime), toDatabaseValue(postgres, field, eventTime))
    }

    /**
     * Invalid time zones must still fail through the normal mapping exception translator.
     * Keep the original parameter and batch index even when only a wall-clock conversion is needed.
     */
    @Test
    fun invalidTimestampZoneRetainsParameterDiagnostics() {
        val prior = Kronos.timeZone
        val field = Field("event", "event", KColumnType.TIMESTAMP, kType = typeOf<LocalDateTime>())
        try {
            Kronos.timeZone = "Invalid/Zone"
            val failure = assertFailsWith<ValueMappingException> {
                toDatabaseParameterValue(mysql, mapOf("event" to field), "event", eventTime, batchIndex = 3)
            }
            assertEquals("event", failure.valueName)
            assertEquals(3, failure.batchIndex)
        } finally {
            Kronos.timeZone = prior
        }
    }

    @Test
    fun exactDatabaseValuesRetainIdentity() {
        val amount = BigDecimal("987654321.123450000")
        val date = LocalDate.of(2024, 2, 29)
        val time = LocalTime.of(12, 1, 59, 123456789)
        assertSame(amount, bindExact<BigDecimal?>(amount))
        assertSame(date, bindExact(date))
        assertSame(time, bindExact(time))
        assertSame(eventTime, bindExact(eventTime))
    }

    /**
     * The same fields may be reused against different databases. Always consult the wrapper's current
     * policy before passing through a local timestamp or choosing the Boolean representation.
     */
    @Test
    fun changingDialectReshapesTemporalAndBooleanParameters() {
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override var sqlDialect: SqlDialect = SqlDialect.MySql
        }
        val flag = Field("enabled", "enabled", kType = typeOf<Boolean?>())
        val event = Field("event", "event", KColumnType.DATETIME, kType = typeOf<LocalDateTime>())
        assertEquals(0, toDatabaseValue(wrapper, flag, false))
        assertEquals(1, toDatabaseValue(wrapper, flag, true))
        assertSame(eventTime, toDatabaseValue(wrapper, event, eventTime))

        // Neither the latest physical type nor the current value may leak into the next binding.
        wrapper.sqlDialect = SqlDialect.PostgreSql
        assertEquals(true, toDatabaseValue(wrapper, flag, true))
        assertNull(toDatabaseValue(wrapper, flag, null))
        assertEquals(Timestamp.valueOf(eventTime), toDatabaseValue(wrapper, event, eventTime))
    }

    /**
     * Text-backed temporal fields must use their formatter even when the value already matches
     * the field's exact Kotlin type. No text convention applies to native local timestamps.
     */
    @Test
    fun everyTemporalTextColumnKeepsItsFormat() {
        val types = listOf(
            KColumnType.CHAR, KColumnType.VARCHAR, KColumnType.TEXT, KColumnType.LONGTEXT,
            KColumnType.CLOB, KColumnType.NVARCHAR, KColumnType.NCHAR, KColumnType.NCLOB,
            KColumnType.MEDIUMTEXT
        )
        val info = StaticTypeInfo(StaticTypeRef("java.time.LocalDateTime", false))
        for (type in types) {
            val field = Field("event", "event", type, dateFormat = "uuuuMMdd-HHmmss",
                kType = typeOf<LocalDateTime>(), typeInfo = info)
            assertEquals("20260724-150642", toDatabaseValue(mysql, field, eventTime), type.name)
        }
    }

    /**
     * Even an exact Boolean can be redirected by a codec installed while the wrapper resolves its
     * current dialect. Sampling codec membership too early would bind the default integer instead.
     */
    @Test
    fun dialectResolutionPrecedesTheCodecDecision() {
        val flag = Field("flag", "flag", KColumnType.BIT, kType = typeOf<Boolean>())
        var registration: AutoCloseable? = null
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override val sqlDialect: SqlDialect
                get() {
                    if (registration == null) {
                        registration = Kronos.registerValueCodec(valueCodec(
                            supports = { _, context -> context.field === flag },
                            convert = { _, _ -> 17 }
                        ))
                    }
                    return SqlDialect.MySql
                }
        }
        try {
            assertEquals(17, toDatabaseValue(wrapper, flag, true))
        } finally {
            registration?.close()
        }
        assertEquals(1, toDatabaseValue(mysql, flag, true))
    }

    /**
     * A codec can override even a directly bindable amount between two rows. It must receive both
     * logical descriptors, and closing the registration must restore the next row's native value.
     */
    @Test
    fun decimalOverridesAndSerializedStorageRemainObservable() {
        val info = StaticTypeInfo(StaticTypeRef("java.math.BigDecimal", false))
        val field = Field("amount", "amount", kType = typeOf<BigDecimal>(), typeInfo = info)
        val amount = BigDecimal("7.200")
        val fields = mapOf("amount" to field)
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context -> context.field === field && context.direction == ValueCodecDirection.ENCODE },
            convert = { _, context ->
                assertSame(info, context.sourceTypeInfo)
                assertSame(info, context.targetTypeInfo)
                "overridden"
            }
        ))
        try {
            assertEquals("overridden", toDatabaseParameterValue(mysql, fields, "amount", amount, batchIndex = 4))
        } finally {
            registration.close()
        }
        assertSame(amount, toDatabaseParameterValue(mysql, fields, "amount", amount, batchIndex = 5))
        // A matching runtime class does not authorize bypassing a serialized storage contract.
        assertFailsWith<ValueMappingException> { toDatabaseValue(mysql, field.copy(serializable = true), amount) }
    }
}
