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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.Kronos
import com.kotlinorm.beans.UnsupportedTypeException
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.database.SqlManager
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.enums.ValueCodecOrigin
import com.kotlinorm.enums.ValueStorage
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.exceptions.InvalidKPojoFactoryResult
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.ValueCodecRegistration
import com.kotlinorm.interfaces.serializedValueCodec
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.utils.KPojoFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.math.BigDecimal
import java.sql.Blob
import java.sql.Clob
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLXML
import java.sql.SQLException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.sql.Types
import java.time.LocalDateTime
import org.postgresql.util.PGobject
import kotlin.reflect.KType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.reflect.typeOf

class KronosResultMappingTest {
    @Test
    fun `oracle number boolean mapping reads numeric value before driver object conversion`() {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 1
        every { metaData.getColumnType(1) } returns Types.NUMERIC
        every { metaData.getColumnTypeName(1) } returns "NUMBER"
        every { metaData.getColumnLabel(1) } returns "flag_value"

        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData
        every { resultSet.next() } returnsMany listOf(true, false)
        every { resultSet.getBigDecimal(1) } returns BigDecimal.ZERO
        every { resultSet.getObject(1) } returns true

        val context = KronosStatementContext(
            originalSql = "SELECT flag_value FROM kt_integration_typed_value",
            jdbcSql = "SELECT flag_value FROM kt_integration_typed_value",
            params = emptyList(),
            parameterNames = emptyList(),
            operationType = KOperationType.SELECT,
            dbType = DBType.Oracle,
            databaseProductName = "Oracle",
            config = KronosJdbcConfig(DBType.Oracle, "Oracle", "jdbc:oracle:thin:@localhost:1521/FREEPDB1", "Oracle JDBC")
        )

        val values = KronosResultMappers.toList(resultSet, typeOf<Boolean>(), context)

        assertEquals(listOf(false), values)
        verify(exactly = 0) { resultSet.getObject(1) }
    }

    /**
     * Exercise the benchmark's entity terminal rather than the constructor callback.
     * The first row resolves the declaration. From the second row onward the getter
     * is fixed, but registering a codec in the driver still affects that same row.
     */
    @Test
    fun postgresEntityBindsPhysicalGetterOnceAndKeepsLiveDecoding() {
        val context = genericContext(KronosJdbcConfig(
            DBType.Postgres, "PostgreSQL", "jdbc:postgresql:test", "PostgreSQL JDBC Driver"
        ))
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        var codec: ValueCodecRegistration? = null
        try {
            val cursor = singleColumnResultSet(listOf(1, 2, 3), "id")
            val driver = cursor.metaData
            var metadataReads = 0
            every { cursor.metaData } answers {
                // Binding the second row must reuse the first row's label metadata.
                metadataReads++
                driver
            }
            every { driver.getColumnType(1) } returns Types.INTEGER
            var index = 1
            every { cursor.getInt(1) } answers {
                if (++index == 2) {
                    codec = Kronos.registerValueCodec(valueCodec(
                        supports = { value, declaration -> value == 2 && declaration.targetType == typeOf<Int?>() },
                        convert = { _, _ -> 22 }
                    ))
                } else {
                    codec?.close()
                }
                index
            }
            val entities = KronosResultMappers.toList(cursor, type, context)
            assertEquals(listOf<Int?>(1, 22, 3), entities.map { (it as JdbcMappedPojo).id })
            assertEquals(1, metadataReads)
            verify(exactly = 1) { driver.getColumnType(1) }
            verify(exactly = 1) { cursor.getObject(1) }
            verify(exactly = 2) { cursor.getInt(1) }
        } finally {
            codec?.close()
            factory.close()
        }
    }

    /**
     * A reader installed during a physical getter applies to the next cell.
     * The setter must still observe a handled null and each row must own its instance.
     */
    @Test
    fun mysqlEntityHonorsPhysicalReaderInstalledAfterBinding() {
        val context = genericContext(KronosJdbcConfig(
            DBType.Mysql, "MySQL", "jdbc:mysql:test", "MySQL Connector/J"
        ))
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            val cursor = singleColumnResultSet(listOf(1, 2, 3), "id")
            val metadata = cursor.metaData
            every { metadata.getColumnTypeName(1) } returns "INT"
            every { cursor.getInt(1) } answers {
                context.config.columnMappers.register(KronosPhysicalValueReader { _, _, _ ->
                    KronosPhysicalReadResult.Handled(null)
                })
                2
            }

            // The first row calls getObject, the second getInt, the third only the new reader.
            val entities = KronosResultMappers.toList(cursor, type, context)
            assertEquals(listOf<Int?>(1, 2, null), entities.map { (it as JdbcMappedPojo).id })
            verify(exactly = 1) { metadata.getColumnTypeName(1) }
            verify(exactly = 1) { cursor.getObject(1) }
            verify(exactly = 1) { cursor.getInt(1) }
        } finally {
            factory.close()
        }
    }

    @Test
    fun `explicit KPojo fields retarget Number projection metadata before one JDBC decode`() {
        val number = com.kotlinorm.utils.StaticTypeInfo(com.kotlinorm.utils.StaticTypeRef("kotlin.Number", true))
        val sourceField = Field("raw_total", "sourceTotal", kType = typeOf<Number?>(), typeInfo = number)
        var matches = 0
        val codec = Kronos.registerValueCodec(valueCodec(supports = { _, context ->
            matches++
            assertEquals(typeOf<Int?>(), context.targetType)
            assertEquals(sourceField, context.field)
            assertEquals(null, context.targetTypeInfo)
            false
        }, convert = { _, _ -> error("Unmatched codec must not run") }))
        val factory = Kronos.registerKPojoFactory(typeOf<JdbcMappedPojo>(), KPojoFactory { JdbcMappedPojo() })
        try {
            val task = KronosAtomicQueryTask("SELECT COUNT(*) AS id", targetType = typeOf<JdbcMappedPojo>(),
                resultColumns = mapOf("id" to ResultColumnMetadata(typeOf<Number?>(), sourceField)))
            val resultSet = numberResultSet(BigDecimal("4"), "id")
            every { resultSet.getObject(1) } returns BigDecimal("4")
            val result = KronosResultMappers.toList(resultSet, task, genericContext()).single() as JdbcMappedPojo
            assertEquals(4, result.id)
            assertEquals(1, matches)
            verify(exactly = 1) { resultSet.getObject(1) }
            verify(exactly = 0) { resultSet.getBigDecimal(1) }
        } finally { codec.close(); factory.close() }
    }

    @Test
    fun `map rows use query result column types case insensitively`() {
        val resultSet = numberResultSet(BigDecimal("5"), "ID")
        val context = oracleContext()
        val task = KronosAtomicQueryTask(
            sql = "SELECT id FROM kt_integration_user",
            targetType = typeOf<Map<String, Any?>>(),
            resultColumns = mapOf("id" to ResultColumnMetadata(typeOf<Int?>(), columnLabel = "id"))
        )

        val rows = KronosResultMappers.toList(resultSet, task, context)

        assertEquals(5, (rows.single() as Map<*, *>)["ID"])
    }

    @Test
    fun `map rows preserve allocated duplicate projection labels and target types`() {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 2
        every { metaData.getColumnLabel(1) } returns "id"
        every { metaData.getColumnLabel(2) } returns "id_1"
        every { metaData.getColumnTypeName(1) } returns "NUMBER"
        every { metaData.getColumnTypeName(2) } returns "NUMBER"

        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData
        every { resultSet.next() } returnsMany listOf(true, false)
        every { resultSet.getBigDecimal(1) } returns BigDecimal("5")
        every { resultSet.getBigDecimal(2) } returns BigDecimal("6")

        val task = KronosAtomicQueryTask(
            sql = "SELECT id, id AS id_1 FROM kt_integration_user",
            targetType = typeOf<Map<String, Any?>>(),
            resultColumns = mapOf(
                "id" to ResultColumnMetadata(typeOf<Int?>(), columnLabel = "id"),
                "id_1" to ResultColumnMetadata(typeOf<Long?>(), columnLabel = "id_1"),
            )
        )

        val rows = KronosResultMappers.toList(resultSet, task, oracleContext())

        assertEquals(
            linkedMapOf<String, Any?>("id" to 5, "id_1" to 6L),
            rows.single()
        )
    }

    @Test
    fun `map rows without query column types preserve jdbc numeric values`() {
        val rawValue = BigDecimal("5")
        val resultSet = numberResultSet(rawValue, "ID")
        val context = oracleContext()
        val task = KronosAtomicQueryTask(
            sql = "SELECT id FROM kt_integration_user",
            targetType = typeOf<Map<String, Any?>>()
        )

        val rows = KronosResultMappers.toList(resultSet, task, context)

        assertEquals(rawValue, (rows.single() as Map<*, *>)["ID"])
    }

    @Test
    fun `Map star and Any values bypass semantic codecs`() {
        var conversions = 0
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context ->
                context.direction == ValueCodecDirection.DECODE &&
                    context.origin == ValueCodecOrigin.DATABASE &&
                    context.targetType in setOf(typeOf<Any>(), typeOf<Any?>())
            },
            convert = { _, _ ->
                conversions++
                "converted"
            }
        ))
        try {
            val rowsByType = listOf(
                typeOf<Map<String, *>>(),
                typeOf<Map<String, Any>>(),
                typeOf<Map<String, Any?>>()
            ).map { targetType ->
                KronosResultMappers.toList(
                    singleColumnResultSet(listOf("raw"), "payload"),
                    targetType,
                    genericContext()
                )
            }

            assertEquals(
                List(3) { listOf(mapOf("payload" to "raw")) },
                rowsByType
            )
            assertEquals(0, conversions)
        } finally {
            registration.close()
        }
    }

    @Test
    fun `typed scalar invokes the unified database codec exactly once`() {
        var conversions = 0
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context ->
                context.direction == ValueCodecDirection.DECODE &&
                    context.origin == ValueCodecOrigin.DATABASE &&
                    context.targetType == typeOf<DatabaseMarker>()
            },
            convert = { value, _ ->
                conversions++
                DatabaseMarker(value.toString())
            }
        ))
        try {
            val task = KronosAtomicQueryTask(
                sql = "SELECT marker",
                targetType = typeOf<DatabaseMarker>(),
                resultColumns = mapOf(
                    "marker" to ResultColumnMetadata(typeOf<DatabaseMarker>(), columnLabel = "marker")
                )
            )

            val rows = KronosResultMappers.toList(
                singleColumnResultSet(listOf("raw"), "marker"),
                task,
                genericContext()
            )

            assertEquals(listOf(DatabaseMarker("raw")), rows)
            assertEquals(1, conversions)
        } finally {
            registration.close()
        }
    }

    @Test
    fun `untyped scalar Any bypasses semantic codecs without result metadata`() {
        var conversions = 0
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context ->
                context.direction == ValueCodecDirection.DECODE &&
                    context.origin == ValueCodecOrigin.DATABASE &&
                    context.targetType == typeOf<Any?>()
            },
            convert = { _, _ ->
                conversions++
                "converted"
            }
        ))
        try {
            val rows = KronosResultMappers.toList(
                singleColumnResultSet(listOf("raw"), "payload"),
                typeOf<Any?>(),
                genericContext()
            )

            assertEquals(listOf("raw"), rows)
            assertEquals(0, conversions)
        } finally {
            registration.close()
        }
    }

    /**
     * A cursor binds its column layout once. A mode change during a physical
     * read must affect that row and must never disable the physical reader.
     */
    @Test
    fun `codec policy can change between JDBC rows without replacing the cursor`() {
        val original = Kronos.codec.mode
        var calls = 0
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, context -> value == "raw" && context.targetType == typeOf<String>() },
            convert = { _, _ ->
                calls++
                "converted"
            }
        ))
        try {
            val modes = listOf(CodecMode.CUSTOM_ONLY, CodecMode.DISABLED, CodecMode.AUTO)
            val cursor = singleColumnResultSet(List(modes.size) { "raw" }, "name")
            var reads = 0
            // The same label and physical value have different logical interpretations.
            every { cursor.getObject(1) } answers {
                Kronos.codec.mode = modes[reads++]
                "raw"
            }
            val rows = KronosResultMappers.toList(cursor, typeOf<String>(), genericContext())
            assertEquals(listOf("converted", "raw", "converted"), rows)
            assertEquals(3, reads)
            assertEquals(2, calls)
        } finally {
            Kronos.codec.mode = original
            registration.close()
        }
    }

    /** Both modes keep built-in enum decoding even when ordinary scalar coercion is restricted. */
    @Test
    fun `scalar enum decoding uses generated metadata in strict and auto modes`() {
        val previousMode = Kronos.codec.mode
        try {
            listOf(CodecMode.AUTO, CodecMode.STRICT).forEach { mode ->
                Kronos.codec.mode = mode
                val rows = KronosResultMappers.toList(
                    singleColumnResultSet(listOf("READY"), "statusAlias"),
                    typeOf<JdbcStatus>(),
                    genericContext()
                )

                assertEquals(listOf(JdbcStatus.READY), rows)
            }
        } finally {
            Kronos.codec.mode = previousMode
        }
    }

    @Test
    fun `typed Map value type decodes enum and date aliases without field metadata`() {
        val enumTask = KronosAtomicQueryTask(
            sql = "SELECT status AS statusAlias",
            targetType = typeOf<Map<String, JdbcStatus>>()
        )
        val dateTask = KronosAtomicQueryTask(
            sql = "SELECT created_at AS createdAlias",
            targetType = typeOf<Map<String, LocalDateTime>>()
        )

        val enumRows = KronosResultMappers.toList(
            singleColumnResultSet(listOf("ARCHIVED"), "statusAlias"),
            enumTask,
            genericContext()
        )
        val dateRows = KronosResultMappers.toList(
            singleColumnResultSet(listOf("2026-07-21 13:14:15"), "createdAlias"),
            dateTask,
            genericContext()
        )

        assertEquals(listOf(mapOf("statusAlias" to JdbcStatus.ARCHIVED)), enumRows)
        assertEquals(
            listOf(mapOf("createdAlias" to LocalDateTime.of(2026, 7, 21, 13, 14, 15))),
            dateRows
        )
    }

    @Test
    fun `typed Map value type overrides planner type while preserving field storage metadata`() {
        val requestedType = typeOf<Int>()
        val plannerType = typeOf<DatabaseMarker>()
        val field = Field(
            columnName = "payload",
            name = "payload",
            kType = plannerType,
            serializable = true,
        )
        val seenTargets = mutableListOf<KType>()
        val seenFields = mutableListOf<Field?>()
        val seenStorage = mutableListOf<ValueStorage>()
        val supportedTypes = setOf(requestedType, plannerType)
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { _, context ->
                context.direction == ValueCodecDirection.DECODE &&
                    context.origin == ValueCodecOrigin.DATABASE &&
                    context.targetType in supportedTypes
            },
            convert = { value, context ->
                seenTargets += context.targetType
                seenFields += context.field
                seenStorage += context.storage
                if (context.targetType == requestedType) {
                    value.toString().toInt()
                } else {
                    DatabaseMarker(value.toString())
                }
            }
        ))
        try {
            val targetTypes = listOf(
                typeOf<Map<String, Int>>(),
                typeOf<MutableMap<String, Int>>(),
            )
            val rows = targetTypes.map { targetType ->
                KronosResultMappers.toList(
                    singleColumnResultSet(listOf("41"), "payloadAlias"),
                    KronosAtomicQueryTask(
                        sql = "SELECT payload AS payloadAlias",
                        targetType = targetType,
                        resultColumns = mapOf(
                            "payloadAlias" to ResultColumnMetadata(
                                type = plannerType,
                                field = field,
                                columnLabel = "payloadAlias",
                            )
                        )
                    ),
                    genericContext()
                )
            }

            assertEquals(
                listOf(
                    listOf(mapOf("payloadAlias" to 41)),
                    listOf(mapOf("payloadAlias" to 41)),
                ),
                rows
            )
            assertEquals(listOf(requestedType, requestedType), seenTargets)
            assertEquals(listOf<Field?>(field, field), seenFields)
            assertEquals(listOf(ValueStorage.SERIALIZED, ValueStorage.SERIALIZED), seenStorage)
        } finally {
            registration.close()
        }
    }

    @Test
    fun `custom enum codec uses INT and BIGINT field metadata for numeric database values`() {
        val statusType = typeOf<JdbcStatus>()
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, context ->
                context.direction == ValueCodecDirection.DECODE &&
                    context.origin == ValueCodecOrigin.DATABASE &&
                    context.targetType == statusType &&
                    context.field?.type in setOf(KColumnType.INT, KColumnType.BIGINT) &&
                    value is Number
            },
            convert = { value, _ ->
                when ((value as Number).toInt()) {
                    42 -> JdbcStatus.ARCHIVED
                    7 -> JdbcStatus.READY
                    else -> error("unknown numeric status $value")
                }
            }
        ))
        try {
            val rows = listOf(
                KColumnType.INT to 42,
                KColumnType.BIGINT to 7L,
            ).map { (columnType, rawValue) ->
                val field = Field(
                    columnName = "status",
                    name = "status",
                    type = columnType,
                    kType = statusType,
                )
                val task = KronosAtomicQueryTask(
                    sql = "SELECT status AS statusAlias",
                    targetType = typeOf<Map<String, JdbcStatus>>(),
                    resultColumns = mapOf(
                        "statusAlias" to ResultColumnMetadata(
                            type = statusType,
                            field = field,
                            columnLabel = "statusAlias",
                        )
                    )
                )
                KronosResultMappers.toList(
                    singleColumnResultSet(listOf(rawValue), "statusAlias"),
                    task,
                    genericContext()
                )
            }

            assertEquals(
                listOf(
                    listOf(mapOf("statusAlias" to JdbcStatus.ARCHIVED)),
                    listOf(mapOf("statusAlias" to JdbcStatus.READY)),
                ),
                rows
            )
        } finally {
            registration.close()
        }
    }

    @Test
    fun `nullable typealias Map with nullable String key decodes its value type`() {
        val rows = KronosResultMappers.toList(
            singleColumnResultSet(listOf("READY"), "statusAlias"),
            typeOf<NullableJdbcStatusMap?>(),
            genericContext()
        )

        assertEquals(listOf(mapOf("statusAlias" to JdbcStatus.READY)), rows)
    }

    @Test
    fun `mutable and star keyed Map targets retain map row semantics`() {
        val targetTypes = listOf(
            typeOf<MutableMap<String, JdbcStatus>>(),
            typeOf<Map<*, JdbcStatus>>()
        )

        val rowsByType = targetTypes.map { targetType ->
            KronosResultMappers.toList(
                singleColumnResultSet(listOf("ARCHIVED"), "statusAlias"),
                targetType,
                genericContext()
            )
        }

        assertEquals(
            listOf(
                listOf(mapOf("statusAlias" to JdbcStatus.ARCHIVED)),
                listOf(mapOf("statusAlias" to JdbcStatus.ARCHIVED))
            ),
            rowsByType
        )
    }

    @Test
    fun `raw Map Any retains its non-null bound while nullable and star preserve SQL NULL`() {
        listOf(typeOf<Map<String, Any?>>(), typeOf<Map<String, *>>(), typeOf<Map<*, *>>(),
            typeOf<MutableMap<String?, Int?>>()).forEach { target ->
            assertEquals(listOf(mapOf("payload" to null)), KronosResultMappers.toList(
                singleColumnResultSet(listOf(null), "payload"), target, genericContext()))
        }
        assertFailsWith<IllegalArgumentException> {
            KronosResultMappers.toList(singleColumnResultSet(listOf(null), "payload"),
                typeOf<Map<String, Any>>(), genericContext())
        }
    }

    @Test
    fun `fixed and reordered Map subtypes are rejected before reading rows`() {
        val targetTypes = listOf(
            typeOf<JdbcStringMap>(),
            typeOf<JdbcReorderedMap<JdbcStatus, String>>()
        )

        targetTypes.forEach { targetType ->
            val resultSet = mockk<ResultSet>(relaxed = true)

            val exception = assertFailsWith<UnsupportedTypeException> {
                KronosResultMappers.toList(resultSet, targetType, genericContext())
            }

            assertEquals(
                "Unsupported Map result type $targetType: row mapping returns LinkedHashMap " +
                    "and supports only direct Map or MutableMap declarations",
                exception.message
            )
            verify(exactly = 0) { resultSet.next() }
            verify(exactly = 0) { resultSet.getObject(1) }
        }
    }

    @Test
    fun `direct Map with non String key is rejected before reading rows`() {
        val resultSet = mockk<ResultSet>(relaxed = true)
        val targetType = typeOf<Map<Int, JdbcStatus>>()

        val exception = assertFailsWith<UnsupportedTypeException> {
            KronosResultMappers.toList(resultSet, targetType, genericContext())
        }

        assertEquals(
            "Unsupported Map key type ${typeOf<Int>()} in $targetType: " +
                "row labels require String, String?, or *",
            exception.message
        )
        verify(exactly = 0) { resultSet.next() }
        verify(exactly = 0) { resultSet.getObject(1) }
    }

    /** Explicit serialized codecs remain active and receive the full logical result type in strict mode. */
    @Test
    fun `serialized enum list uses field storage and complete KType in strict mode`() {
        var decodedType: KType? = null
        val registration = Kronos.registerValueCodec(serializedValueCodec(
            encode = { _, _ -> error("encode must not be called while reading a result") },
            decode = { text, type ->
                decodedType = type
                text.removePrefix("[").removeSuffix("]")
                    .split(',')
                    .filter(String::isNotBlank)
                    .map { JdbcStatus.valueOf(it.trim()) }
            }
        ))
        val previousMode = Kronos.codec.mode
        try {
            Kronos.codec.mode = CodecMode.STRICT
            val requestedValueType = typeOf<List<JdbcStatus>>()
            val fieldType = typeOf<List<JdbcStatus>?>()
            val field = Field("statuses", "statuses", kType = fieldType, serializable = true)
            val task = KronosAtomicQueryTask(
                sql = "SELECT statuses AS statusesAlias",
                targetType = typeOf<Map<String, List<JdbcStatus>>>(),
                resultColumns = mapOf(
                    "statusesAlias" to ResultColumnMetadata(fieldType, field, columnLabel = "statusesAlias")
                )
            )

            val rows = KronosResultMappers.toList(
                singleColumnResultSet(listOf("[READY, ARCHIVED]"), "statusesAlias"),
                task,
                genericContext()
            )

            assertEquals(
                listOf(mapOf("statusesAlias" to listOf(JdbcStatus.READY, JdbcStatus.ARCHIVED))),
                rows
            )
            assertEquals(requestedValueType, decodedType)
        } finally {
            Kronos.codec.mode = previousMode
            registration.close()
        }
    }

    @Test
    fun `typed database date decoding honors field date format`() {
        val targetType = typeOf<LocalDateTime?>()
        val field = Field(
            columnName = "created_at",
            name = "createdAt",
            dateFormat = "dd/MM/yyyy HH:mm",
            kType = targetType
        )
        val task = KronosAtomicQueryTask(
            sql = "SELECT created_at",
            targetType = typeOf<Map<String, Any?>>(),
            resultColumns = mapOf(
                "created_at" to ResultColumnMetadata(targetType, field, columnLabel = "created_at")
            )
        )

        val rows = KronosResultMappers.toList(
            singleColumnResultSet(listOf("21/07/2026 13:14"), "created_at"),
            task,
            genericContext()
        )

        assertEquals(
            listOf(mapOf("created_at" to LocalDateTime.of(2026, 7, 21, 13, 14))),
            rows
        )
    }

    @Test
    fun `serialized scalar uses result column storage metadata`() {
        val registration = Kronos.registerValueCodec(serializedValueCodec(
            encode = { _, _ -> error("encode must not be called while reading a result") },
            decode = { text, _ -> listOf(JdbcStatus.valueOf(text)) }
        ))
        try {
            val type = typeOf<List<JdbcStatus>>()
            val field = Field("statuses", "statuses", kType = type, serializable = true)
            val task = KronosAtomicQueryTask(
                sql = "SELECT statuses AS statusesAlias",
                targetType = type,
                resultColumns = mapOf(
                    "statusesAlias" to ResultColumnMetadata(type, field, columnLabel = "statusesAlias")
                )
            )

            val rows = KronosResultMappers.toList(
                singleColumnResultSet(listOf("READY"), "statusesAlias"),
                task,
                genericContext()
            )

            assertEquals(listOf(listOf(JdbcStatus.READY)), rows)
        } finally {
            registration.close()
        }
    }

    @Test
    fun `KPojo aliases use task metadata before target field fallback`() {
        val registration = Kronos.registerValueCodec(serializedValueCodec(
            encode = { _, _ -> error("encode must not be called while reading a result") },
            decode = { text, _ -> text.split(',').map(JdbcStatus::valueOf) }
        ))
        val factory = Kronos.registerKPojoFactory(
            typeOf<JdbcProjectionPojo>(),
            KPojoFactory { JdbcProjectionPojo() }
        )
        try {
            val statusType = typeOf<JdbcStatus?>()
            val statusesType = typeOf<List<JdbcStatus>?>()
            val dateType = typeOf<LocalDateTime?>()
            val task = KronosAtomicQueryTask(
                sql = "SELECT status AS statusAlias, statuses AS statusesAlias, created_at AS createdAlias",
                targetType = typeOf<JdbcProjectionPojo>(),
                resultColumns = mapOf(
                    "statusAlias" to ResultColumnMetadata(
                        statusType,
                        Field("status", "status", kType = statusType),
                        columnLabel = "statusAlias"
                    ),
                    "statusesAlias" to ResultColumnMetadata(
                        statusesType,
                        Field("statuses", "statuses", kType = statusesType, serializable = true),
                        columnLabel = "statusesAlias"
                    ),
                    "createdAlias" to ResultColumnMetadata(
                        dateType,
                        Field("created_at", "createdAt", dateFormat = "dd/MM/yyyy HH:mm", kType = dateType),
                        columnLabel = "createdAlias"
                    )
                )
            )

            val rows = KronosResultMappers.toList(
                singleRowResultSet(
                    "statusAlias" to "READY",
                    "statusesAlias" to "READY,ARCHIVED",
                    "createdAlias" to "21/07/2026 13:14"
                ),
                task,
                genericContext()
            ).map { it as JdbcProjectionPojo }

            assertEquals(JdbcStatus.READY, rows.single().statusAlias)
            assertEquals(listOf(JdbcStatus.READY, JdbcStatus.ARCHIVED), rows.single().statusesAlias)
            assertEquals(LocalDateTime.of(2026, 7, 21, 13, 14), rows.single().createdAlias)
        } finally {
            factory.close()
            registration.close()
        }
    }

    @Test
    fun `KPojo aggregate aliases use target KTypes while preserving source storage metadata`() {
        val historyType = typeOf<List<JdbcStatus>?>()
        val decodedTypes = mutableListOf<KType>()
        val codec = Kronos.registerValueCodec(serializedValueCodec(
            encode = { _, _ -> error("encode must not be called while reading a result") },
            decode = { text, type ->
                decodedTypes += type
                listOf(JdbcStatus.valueOf(text))
            }
        ))
        val factory = Kronos.registerKPojoFactory(
            typeOf<JdbcAggregateProjectionPojo>(),
            KPojoFactory { JdbcAggregateProjectionPojo() }
        )
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 2
        every { metaData.getColumnLabel(1) } returns "totalAmount"
        every { metaData.getColumnLabel(2) } returns "statusHistory"
        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData
        every { resultSet.next() } returnsMany listOf(true, true, false)
        every { resultSet.getObject(1) } returnsMany listOf(70L, 40L)
        every { resultSet.getObject(2) } returnsMany listOf("READY", "ARCHIVED")
        val task = KronosAtomicQueryTask(
            sql = "SELECT SUM(amount) AS totalAmount, statuses AS statusHistory",
            targetType = typeOf<JdbcAggregateProjectionPojo>(),
            resultColumns = mapOf(
                "totalAmount" to ResultColumnMetadata(typeOf<Long?>(), columnLabel = "totalAmount"),
                "statusHistory" to ResultColumnMetadata(
                    historyType,
                    Field(
                        "statuses",
                        "statuses",
                        kType = historyType,
                        serializable = true
                    ),
                    columnLabel = "statusHistory"
                )
            )
        )

        try {
            val rows = KronosResultMappers.toList(resultSet, task, genericContext())
                .map { it as JdbcAggregateProjectionPojo }

            assertEquals(
                listOf(
                    JdbcAggregateProjectionValues(70, listOf(JdbcStatus.READY)),
                    JdbcAggregateProjectionValues(40, listOf(JdbcStatus.ARCHIVED))
                ),
                rows.map { JdbcAggregateProjectionValues(it.totalAmount, it.statusHistory) }
            )
            assertEquals(listOf(historyType, historyType), decodedTypes)
        } finally {
            try {
                factory.close()
            } finally {
                codec.close()
            }
        }
    }

    /**
     * Model a five-column join with four children for each of 100 parents.
     * Driver labels are cursor-local. All 2,000 values must be fetched even
     * when a parent repeats, and editing row one cannot affect row two.
     */
    @Test
    fun wideJoinReadsEveryCellOnceAndKeepsIndependentRows() {
        val labels = listOf("id", "name", "childId", "parentId", "childName")
        val result = singleRowResultSet(*labels.map { it to 0 }.toTypedArray())
        val metadata = result.metaData
        val context = genericContext()
        var row = 0
        var calls = 0
        every { result.next() } answers {
            row++
            row <= 400
        }
        // Preserve encounter order and repeat the parent identifier on four consecutive rows.
        for (position in 1..5) {
            every { result.getObject(position) } answers {
                assertEquals(calls++ % 5 + 1, position)
                if (position == 1 || position == 4) (row - 1) / 4 + 1 else row
            }
        }
        val rows = KronosResultMappers.toList(result, typeOf<MutableMap<String, Any?>>(), context)
        assertEquals(400, context.returnedRows)
        assertEquals(401, row)
        assertEquals(2000, calls)
        for (position in 1..5) verify(exactly = 1) { metadata.getColumnLabel(position) }
        val first = rows.first() as LinkedHashMap<*, *>
        assertEquals(labels, first.keys.toList())
        first.clear()
        assertEquals(1, (rows[1] as Map<*, *>)["id"])
        assertEquals(400, (rows.last() as Map<*, *>)["childId"])
    }

    /** A registration between rows must apply immediately, including handled SQL NULL. */
    @Test
    fun mapReaderCanChangeAfterTheFirstRow() {
        val result = singleColumnResultSet(listOf("first", "unused"), "name")
        val context = genericContext()
        every { result.getObject(1) } answers {
            context.config.columnMappers.register(KronosPhysicalValueReader { _, _, _ ->
                KronosPhysicalReadResult.Handled(null)
            })
            "first"
        }
        val rows = KronosResultMappers.toList(result, typeOf<Map<String, *>>(), context)
        assertEquals(listOf(mapOf("name" to "first"), mapOf("name" to null)), rows)
        verify(exactly = 1) { result.getObject(1) }
    }

    /** A later row must still respect the non-null bound even after the layout was validated. */
    @Test
    fun laterMapNullFailsNonNullableAny() {
        val result = singleColumnResultSet(listOf("first", null), "name")
        val context = genericContext()
        assertFailsWith<IllegalArgumentException> {
            KronosResultMappers.toList(result, typeOf<Map<String, Any>>(), context)
        }
        assertEquals(null, context.returnedRows)
        verify(exactly = 2) { result.getObject(1) }
    }

    /** Neither a zero limit nor first() may advance to an unrequested row or inspect its metadata. */
    @Test
    fun boundedMapAndScalarRespectCursorLimits() {
        val result = singleColumnResultSet(listOf(1, 2), "id")
        val context = genericContext()
        assertEquals(emptyList<Any?>(), KronosResultMappers.toObjectList(result, typeOf<Int>(), context, maxRows = 0))
        verify(exactly = 0) { result.next() }
        verify(exactly = 0) { result.metaData }
        val task = KronosAtomicQueryTask("SELECT id", targetType = typeOf<Map<String, Any?>>())
        assertEquals(mapOf("id" to 1), KronosResultMappers.first(result, task, context))
        verify(exactly = 1) { result.next() }
        // The second row is untouched and can still be mapped by the bounded scalar path.
        assertEquals(listOf<Any?>(2), KronosResultMappers.toObjectList(result, typeOf<Int>(), context, maxRows = 1))
        verify(exactly = 2) { result.next() }
    }

    /** Layout reuse is local to one cursor. Each new result must resolve its own labels. */
    @Test
    fun `Map rows reuse labels while retaining independent row values and aliases`() {
        val context = genericContext()
        for (label in listOf("firstAlias", "otherAlias")) {
            val result = singleColumnResultSet(listOf(null, "second"), label)
            val metadata = result.metaData
            val rows = KronosResultMappers.toList(result, typeOf<Map<String, Any?>>(), context)
            assertEquals(listOf(mapOf(label to null), mapOf(label to "second")), rows)
            verify(exactly = 1) { metadata.getColumnLabel(1) }
            verify(exactly = 2) { result.getObject(1) }
        }
    }

    /**
     * A repeated exact label is ambiguous even when its first value was SQL NULL.
     * The second physical read precedes detection. Later columns must never be read.
     */
    @Test
    fun `duplicate Map label after null fails at the second physical read`() {
        val result = singleRowResultSet("id" to null, "id" to 2, "later" to 3)
        val context = genericContext()
        val error = assertFailsWith<IllegalArgumentException> {
            KronosResultMappers.toList(result, typeOf<Map<String, Any?>>(), context)
        }
        assertEquals("Ambiguous row column label 'id'; use a physical row mapper", error.message)
        verifyOrder {
            result.getObject(1)
            result.getObject(2)
        }
        verify(exactly = 0) { result.getObject(3) }
        assertEquals(null, context.returnedRows)
    }

    @Test
    fun `duplicate Map label precedes non-null value validation`() {
        val result = singleRowResultSet("v" to "ok", "v" to null)
        val error = assertFailsWith<IllegalArgumentException> {
            KronosResultMappers.toList(result, typeOf<Map<String, Any>>(), genericContext())
        }
        assertEquals("Ambiguous row column label 'v'; use a physical row mapper", error.message)
    }

    /**
     * Rows must retain LinkedHashMap iteration order and live mutable views. A change
     * through one view must immediately affect its row but cannot affect a second row.
     */
    @Test
    fun `Map results expose independent mutable LinkedHashMap views`() {
        val result = singleColumnResultSet(listOf(null, "other"), "key")
        val rows = KronosResultMappers.toList(result, typeOf<MutableMap<String, Any?>>(), genericContext())
        val first = rows.first() as LinkedHashMap<*, *>
        val keys = first.keys
        val values = first.values
        assertEquals(listOf("key"), keys.toList())
        assertEquals(listOf<Any?>(null), values.toList())
        values.clear()
        assertEquals(true, keys.isEmpty())
        assertEquals(0, first.size)
        assertEquals(mapOf("key" to "other"), rows.last())
    }

    /**
     * Twelve labels hit the default load threshold of a sixteen-slot hash table.
     * Case-distinct labels must remain separate and preserve their physical order.
     */
    @Test
    fun `Map row preserves physical order and case at a capacity boundary`() {
        val labels = listOf("id", "ID") + List(10) { "field$it" }
        val result = singleRowResultSet(*labels.mapIndexed { index, label -> label to index }.toTypedArray())
        val row = KronosResultMappers.toList(result, typeOf<Map<String, Any?>>(), genericContext()).single()
        val map = row as LinkedHashMap<*, *>
        assertEquals(labels, map.keys.toList())
        assertEquals(labels.indices.toList(), map.values.toList())
        val entries = map.entries.iterator()
        assertEquals("id", entries.next().key)
        entries.remove()
        assertEquals(labels.drop(1), map.keys.toList())
    }

    /**
     * Physical readers can change codec registrations while a result is open.
     * Verify both transitions even when every raw value already has the requested class.
     */
    @Test
    fun scalarRowsObserveCodecChangesAfterPhysicalReads() {
        val result = singleColumnResultSet(listOf("a", "b", "c"), "label")
        var registration: ValueCodecRegistration? = null
        var index = 0
        every { result.getObject(1) } answers {
            when (++index) {
                2 -> registration = Kronos.registerValueCodec(valueCodec(
                    supports = { _, context -> context.direction == ValueCodecDirection.DECODE &&
                        context.targetType == typeOf<String>() },
                    convert = { value, _ -> "converted:$value" }
                ))
                3 -> registration?.close()
            }
            "row$index"
        }
        try {
            val rows = KronosResultMappers.toList(result, typeOf<String>(), genericContext())
            assertEquals(listOf("row1", "converted:row2", "row3"), rows)
        } finally {
            registration?.close()
        }
    }

    /**
     * A dialect replaced by a driver callback must be visible to that row's diagnostics.
     * Restore the previous registration even if the expected nullability check fails.
     */
    @Test
    fun scalarFailureUsesCurrentDialectAndAlias() {
        val original = SqlManager.dialectOf(DBType.H2)
        val replacement = SqlManager.dialectOf(DBType.Postgres)
        val result = singleColumnResultSet(listOf("first", null), "alias")
        var index = 0
        every { result.getObject(1) } answers {
            if (++index == 1) "first" else {
                SqlManager.registerDialect(DBType.H2, replacement)
                null
            }
        }
        try {
            val error = assertFailsWith<ValueMappingException> {
                KronosResultMappers.toList(result, typeOf<String>(), genericContext())
            }
            assertEquals(replacement.family.name, error.dialect)
            assertEquals("alias", error.valueName)
        } finally {
            SqlManager.registerDialect(DBType.H2, original)
        }
    }

    /** A decoded null counts as a returned row. An empty cursor must never resolve labels. */
    @Test
    fun firstScalarPreservesPresenceAndNullableValues() {
        val task = KronosAtomicQueryTask("SELECT id", targetType = typeOf<Int?>())
        val result = singleColumnResultSet(listOf(null, 2), "id")
        val context = genericContext()
        assertEquals(null, KronosResultMappers.first(result, task, context))
        assertEquals(1, context.returnedRows)
        verify(exactly = 1) { result.next() }
        // An empty result must reset the previously observed row count.
        val empty = mockk<ResultSet>()
        every { empty.next() } returns false
        assertEquals(null, KronosResultMappers.first(empty, task, context))
        assertEquals(0, context.returnedRows)
        verify(exactly = 0) { empty.metaData }
    }

    /** A missing projection still needs a live codec and the actual label in conversion failures. */
    @Test
    fun firstScalarWithoutDeclarationsUsesTheCurrentDriverLabel() {
        val task = KronosAtomicQueryTask("SELECT payload", targetType = typeOf<DatabaseMarker>())
        var conversions = 0
        val registration = markerCodec { conversions++ }
        try {
            val result = singleColumnResultSet(listOf("raw", "unused"), "payload_text")
            assertEquals(DatabaseMarker("raw"), KronosResultMappers.first(result, task, genericContext()))
            verify(exactly = 1) { result.next() }
            verify(exactly = 1) { result.metaData }
            verify(exactly = 1) { result.getObject(1) }

            val missing = singleColumnResultSet(listOf(null), "other_label")
            val failure = assertFailsWith<ValueMappingException> {
                KronosResultMappers.first(missing, task, genericContext())
            }
            assertEquals("other_label", failure.valueName)
            assertEquals(1, conversions)
        } finally {
            registration.close()
        }
    }

    /** A prefetched SQL NULL must never trigger a second driver read in first(). */
    @Test
    fun firstScalarRetainsOracleLongPrefetchBeforeLabelResolution() {
        val result = singleColumnResultSet(listOf(null, "unused"), "body")
        val metadata = result.metaData
        every { metadata.getColumnTypeName(1) } returns "LONG"
        every { metadata.getColumnType(1) } returns Types.LONGVARCHAR
        val context = oracleContext()
        context.config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST
        val task = KronosAtomicQueryTask("SELECT body", targetType = typeOf<String?>())
        assertEquals(null, KronosResultMappers.first(result, task, context))
        assertEquals(1, context.returnedRows)
        verifyOrder {
            result.next()
            result.getObject(1)
            metadata.getColumnLabel(1)
        }
        verify(exactly = 1) { result.next() }
        verify(exactly = 1) { result.getObject(1) }
    }

    /** The single-row path must invoke exactly one override and leave subsequent rows untouched. */
    @Test
    fun firstEntityUsesRegisteredFactoryWithoutReadAhead() {
        val type = typeOf<JdbcMappedPojo>()
        val task = KronosAtomicQueryTask("SELECT id", targetType = type)
        val entity = JdbcMappedPojo()
        var calls = 0
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory {
            calls++
            entity
        })
        try {
            val result = singleColumnResultSet(listOf(12, 13), "id")
            val context = genericContext()
            // A cold metadata cache can request a separate prototype before mapping.
            KronosResultMappers.toKPojoList(result, type, context, maxRows = 0)
            calls = 0
            // The registered object receives only the first row's assignment.
            assertEquals(true, KronosResultMappers.first(result, task, context) === entity)
            assertEquals(12, entity.id)
            assertEquals(1, context.returnedRows)
            assertEquals(1, calls)
            verify(exactly = 1) { result.next() }
            verify(exactly = 1) { result.getObject(1) }
        } finally {
            factory.close()
        }
    }

    /** A successful first row must not suppress validation or conversion for subsequent rows. */
    @Test
    fun scalarExactMatchDoesNotDetermineLaterRows() {
        val rows = singleColumnResultSet(listOf<Any?>(1, 2, null), "id")
        val values = KronosResultMappers.toObjectList(rows, typeOf<Int?>(), genericContext())
        assertEquals(listOf<Any?>(1, 2, null), values)
        val nullable = singleColumnResultSet(listOf("first", null), "label")
        assertFailsWith<ValueMappingException> {
            KronosResultMappers.toObjectList(nullable, typeOf<String>(), genericContext())
        }
    }

    @Test
    fun `scalar layout reads metadata once and does not read ahead on an empty result`() {
        val result = singleColumnResultSet(listOf("one", "two"), "label")
        val metadata = result.metaData
        val context = genericContext()
        assertEquals(listOf("one", "two"), KronosResultMappers.toObjectList(result, typeOf<String>(), context))
        verify(exactly = 1) { metadata.getColumnLabel(1) }
        val empty = mockk<ResultSet>()
        every { empty.next() } returns false
        assertEquals(emptyList<Any?>(), KronosResultMappers.toObjectList(empty, typeOf<String>(), context))
        verify(exactly = 0) { empty.metaData }
    }

    /** Register on both sides of a snapshot to catch accidental sharing of mutable reader arrays. */
    @Test
    fun `physical and vendor registrations stay local to their snapshots`() {
        val original = KronosColumnMapperRegistry()
        original.registerVendorReader(KronosVendorValueReader { _, _, _, _ -> "original" })
        val snapshot = original.copy()
        snapshot.registerVendorReader(KronosVendorValueReader { _, _, _, _ -> "copy" })
        val row = singleRowResultSet("v" to "raw")
        val context = genericContext()
        assertEquals("original", original.readJdbcValue(row, 1, context))
        original.register(KronosPhysicalValueReader { _, _, _ -> KronosPhysicalReadResult.Handled(null) })
        assertEquals("copy", snapshot.readJdbcValue(row, 1, context))
        assertEquals(null, original.readJdbcValue(row, 1, context))
    }

    /** Reusing the field layout must never reuse an entity or a previously decoded value. */
    @Test
    fun `KPojo rows receive one codec conversion each and fresh factory instances`() {
        var conversions = 0
        val codec = markerCodec { conversions++ }
        val factory = Kronos.registerKPojoFactory(
            typeOf<JdbcMappedPojo>(),
            KPojoFactory { JdbcMappedPojo() }
        )
        try {
            val result = singleColumnResultSet(listOf("first", "second"), "marker")
            val metadata = result.metaData
            val rows = KronosResultMappers.toList(
                result,
                typeOf<JdbcMappedPojo>(),
                genericContext()
            ).map { it as JdbcMappedPojo }

            verify(exactly = 1) { metadata.getColumnLabel(1) }
            assertEquals(
                listOf(DatabaseMarker("first"), DatabaseMarker("second")),
                rows.map { it.marker }
            )
            assertEquals(false, rows[0] === rows[1])
            assertEquals(2, conversions)
        } finally {
            factory.close()
            codec.close()
        }
    }

    /**
     * A bounded read must not probe the driver for another row. This covers both
     * entry into the first-row path and termination after the repeated loop.
     */
    @Test
    fun entityCursorHonorsRowLimitsWithoutReadAhead() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            for (limit in 0..3) {
                val result = singleColumnResultSet(listOf(1, 2, 3, 4), "id")
                val context = genericContext()
                val rows = KronosResultMappers.toKPojoList(result, type, context, maxRows = limit)
                assertEquals((1..limit).toList(), rows.map { (it as JdbcMappedPojo).id })
                assertEquals(limit, context.returnedRows)
                // Both metadata lookup and the next cursor advance are observable.
                verify(exactly = limit) { result.next() }
                verify(exactly = limit) { result.getObject(1) }
                if (limit == 0) verify(exactly = 0) { result.metaData }
            }
        } finally {
            factory.close()
        }
    }

    /**
     * Resolve every column before the first read, including unmatched labels.
     * The two aliases target the same setter. Both assignments must run, and the
     * final value must come from the later physical column rather than the first.
     */
    @Test
    fun entityLayoutSkipsGapsAndKeepsDuplicateAssignmentsInOrder() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            val result = singleRowResultSet("unused" to 99, "id" to 7, "extra" to 8, "ID" to 9)
            val metadata = result.metaData
            val entity = KronosResultMappers.toKPojoList(result, type, genericContext()).single()
            assertEquals(9, (entity as JdbcMappedPojo).id)
            // The plan must not interleave alias resolution with physical reads.
            verifyOrder {
                metadata.getColumnLabel(4)
                result.getObject(2)
                result.getObject(4)
            }
            verify(exactly = 0) { result.getObject(1) }
            verify(exactly = 0) { result.getObject(3) }
        } finally {
            factory.close()
        }
    }

    /**
     * A gap after the first property requires backfilling its original position.
     * Both rows must visit only the two ID cells in driver order, and the mixed-case
     * alias must still target the lowercase setter after the cursor advances.
     */
    @Test
    fun entityLayoutKeepsDensePrefixAcrossRowsAndLaterGaps() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            val result = singleRowResultSet("id" to 1, "gap" to 0, "Id" to 2, "unused" to 0)
            every { result.next() } returnsMany listOf(true, true, false)
            every { result.getObject(1) } returnsMany listOf(1, 3)
            every { result.getObject(3) } returnsMany listOf(2, 4)
            val rows = KronosResultMappers.toKPojoList(result, type, genericContext())
            assertEquals(listOf(2, 4), rows.map { (it as JdbcMappedPojo).id })
            // Physical positions remain stable across both mappings.
            verify(exactly = 2) { result.getObject(1) }
            verify(exactly = 0) { result.getObject(2) }
            verify(exactly = 2) { result.getObject(3) }
            verify(exactly = 0) { result.getObject(4) }
        } finally {
            factory.close()
        }
    }

    /**
     * A conflicting alias discovered late in a projection must fail before any
     * ordinary field is read. Even an unbounded query cannot advance to row two
     * to decide whether the projection is worth retaining.
     */
    @Test
    fun ambiguousEntityLabelFailsBeforePhysicalReadsOrReadAhead() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            val result = singleRowResultSet("id" to 1, "Id" to 2)
            // The first label is exact. The second has two unequal case-insensitive matches.
            val declared = mapOf(
                "id" to ResultColumnMetadata(typeOf<Int>(), columnLabel = "id"),
                "ID" to ResultColumnMetadata(typeOf<Int>(), columnLabel = "ID")
            )
            val error = assertFailsWith<IllegalStateException> {
                KronosResultMappers.toKPojoList(result, type, genericContext(), declared)
            }
            assertEquals("Ambiguous result column metadata for label 'Id': [ID, id]", error.message)
            verify(exactly = 1) { result.next() }
            verify(exactly = 0) { result.getObject(1) }
            verify(exactly = 0) { result.getObject(2) }
        } finally {
            factory.close()
        }
    }

    /**
     * A task's SQL may have been edited after planning. An underestimated page
     * size must not truncate rows. A giant limit must not allocate a giant list
     * or identity map before the cursor can report its actual end.
     */
    @Test
    fun entityPageEstimateDoesNotControlCursorTermination() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            for (limit in listOf(2, Int.MAX_VALUE)) {
                val task = KronosAtomicQueryTask(
                    sql = "SELECT id FROM users",
                    statement = SqlQuery.Select(limit = SqlLimit.limit(limit)),
                    targetType = type
                )
                val result = singleColumnResultSet(listOf(1, 2, 3), "id")
                val context = genericContext()
                val rows = KronosResultMappers.toList(result, task, context)
                // Both the public result and the statement observer see the full result.
                assertEquals(listOf(1, 2, 3), rows.map { (it as JdbcMappedPojo).id })
                assertEquals(3, context.returnedRows)
                verify(exactly = 4) { result.next() }
            }
        } finally {
            factory.close()
        }
    }

    /**
     * A long cursor promotes its identity checks from direct comparisons to
     * an index. A duplicate from the initial prefix must still be rejected
     * before its next physical read, even after the index has grown.
     */
    @Test
    fun entityCursorRejectsReuseAcrossIdentityIndexGrowth() {
        val type = typeOf<JdbcMappedPojo>()
        val first = JdbcMappedPojo()
        var index = 0
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory {
            when (index++) {
                0, 300 -> first
                else -> JdbcMappedPojo()
            }
        })
        try {
            val result = singleColumnResultSet((1..301).toList(), "id")
            // Keep row identity independent of cold-cache prototype construction.
            KronosResultMappers.toKPojoList(result, type, genericContext(), maxRows = 0)
            index = 0
            assertFailsWith<InvalidKPojoFactoryResult> {
                KronosResultMappers.toKPojoList(result, type, genericContext())
            }
            // The rejected row cannot overwrite the first instance.
            assertEquals(1, first.id)
            verify(exactly = 300) { result.getObject(1) }
        } finally {
            factory.close()
        }
    }

    /**
     * Force two distinct objects to share a probe slot, then reuse the second
     * one during growth. A collision must neither reject a fresh instance nor
     * hide a duplicate after the table is rebuilt from the ordered prefix.
     */
    @Test
    fun entityIdentityCollisionSurvivesPromotionAndGrowth() {
        val type = typeOf<JdbcMappedPojo>()
        // 129 instances guarantee at least one collision in the low seven bits.
        val pair = List(129) { JdbcMappedPojo() }.groupBy { System.identityHashCode(it) and 127 }
            .values.first { it.size >= 2 }
        var index = 0
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory {
            when (index++) {
                0 -> pair[0]
                16, 32 -> pair[1]
                else -> JdbcMappedPojo()
            }
        })
        try {
            val result = singleColumnResultSet((1..33).toList(), "id")
            val context = genericContext()
            KronosResultMappers.toKPojoList(result, type, context, maxRows = 0)
            index = 0
            // A stale limit must influence allocation only. Row 33 is the first
            // one after resizing and must fail before the next physical read.
            val statement = SqlQuery.Select(limit = SqlLimit.limit(17))
            assertFailsWith<InvalidKPojoFactoryResult> {
                KronosResultMappers.toKPojoList(result, type, context, statement = statement)
            }
            assertEquals(1, pair[0].id)
            assertEquals(17, pair[1].id)
            verify(exactly = 32) { result.getObject(1) }
        } finally {
            factory.close()
        }
    }

    /**
     * Row three reuses row one's instance after an intervening different object.
     * Rejection must happen before a third ordinary JDBC read could overwrite it.
     */
    @Test
    fun reusedFirstEntityIsRejectedBeforeLaterAssignment() {
        val type = typeOf<JdbcMappedPojo>()
        val result = singleColumnResultSet(listOf(11, 22, 33), "id")
        val first = JdbcMappedPojo()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            // Resolve metadata independently of the temporary alternating factory.
            KronosResultMappers.toKPojoList(result, type, genericContext(), maxRows = 0)
            var count = 0
            val alternating = Kronos.registerKPojoFactory(type, KPojoFactory {
                if (++count == 2) JdbcMappedPojo() else first
            })
            try {
                assertFailsWith<InvalidKPojoFactoryResult> {
                    KronosResultMappers.toKPojoList(result, type, genericContext())
                }
                assertEquals(11, first.id)
                verify(exactly = 2) { result.getObject(1) }
            } finally {
                alternating.close()
            }
        } finally {
            factory.close()
        }
    }

    @Test
    fun `indirect KPojo result type follows its declared KType supertypes`() {
        val factory = Kronos.registerKPojoFactory(
            typeOf<JdbcIndirectMappedPojo>(),
            KPojoFactory { JdbcIndirectMappedPojo() }
        )
        try {
            val rows = KronosResultMappers.toList(
                singleColumnResultSet(listOf(BigDecimal("7")), "id"),
                typeOf<JdbcIndirectMappedPojo>(),
                genericContext()
            ).map { it as JdbcIndirectMappedPojo }

            assertEquals(7, rows.single().id)
        } finally {
            factory.close()
        }
    }

    @Test
    fun `KPojo field lookup accepts case indexes that point to the same field`() {
        val factory = Kronos.registerKPojoFactory(
            typeOf<JdbcMappedPojo>(),
            KPojoFactory { JdbcMappedPojo() }
        )
        try {
            val rows = KronosResultMappers.toList(
                singleColumnResultSet(listOf(BigDecimal("7")), "Id"),
                typeOf<JdbcMappedPojo>(),
                genericContext()
            ).map { it as JdbcMappedPojo }

            assertEquals(7, rows.single().id)
        } finally {
            factory.close()
        }
    }

    @Test
    fun `row mapper reads positions labels and Fields once per physical result value`() {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 2
        every { metaData.getColumnLabel(1) } returns "id"
        every { metaData.getColumnLabel(2) } returns "displayName"
        every { metaData.getColumnTypeName(1) } returns "NUMBER"
        every { metaData.getColumnTypeName(2) } returns "VARCHAR"
        every { metaData.getPrecision(1) } returns 10
        every { metaData.getScale(1) } returns 0

        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData
        every { resultSet.next() } returnsMany listOf(true, true, false)
        every { resultSet.getBigDecimal(1) } returnsMany listOf(BigDecimal("7"), BigDecimal("8"))
        every { resultSet.getObject(2) } returnsMany listOf("Ada", "Grace")
        val task = KronosAtomicQueryTask(
            sql = "SELECT id, user_name AS displayName FROM user",
            targetType = typeOf<Any?>(),
            resultColumns = mapOf(
                "id" to ResultColumnMetadata(typeOf<Int>(), columnLabel = "id"),
                "displayName" to ResultColumnMetadata(typeOf<String>(), columnLabel = "displayName")
            )
        )

        val rows = KronosResultMappers.toList(resultSet, task, oracleContext()) { row ->
            listOf(
                row.rowNumber,
                row.get<Int>(1),
                row.get<Int>(1),
                row.get<String>("displayName"),
                row.get<String>(Field("user_name", "displayName")),
                row.get<String>(Field("displayName", ""))
            )
        }

        assertEquals(
            listOf(
                listOf(0, 7, 7, "Ada", "Ada", "Ada"),
                listOf(1, 8, 8, "Grace", "Grace", "Grace")
            ),
            rows
        )
        verify(exactly = 2) { resultSet.getBigDecimal(1) }
        verify(exactly = 2) { resultSet.getObject(2) }
    }

    /**
     * Bind the first exact scalar before adding a codec between two reads.
     * Re-enter result mapping from the codec with an independent cursor. The
     * original row remains live during conversion and expires at callback exit.
     */
    @Test
    fun boundMapperRechecksCodecsAndIsolatesNestedRows() {
        val result = singleColumnResultSet(listOf("one", "two", "three"), "label")
        val task = KronosAtomicQueryTask("SELECT label", targetType = typeOf<Any?>())
        var previous: KronosRow? = null
        var registration: ValueCodecRegistration? = null
        try {
            val rows = KronosResultMappers.toList(result, task, genericContext()) { row ->
                previous?.let { assertFailsWith<IllegalStateException> { it.rowNumber } }
                previous = row
                val decoded = row.get<String>(1)
                if (row.rowNumber == 0) {
                    registration = Kronos.registerValueCodec(valueCodec(
                        supports = { value, _ -> value == "two" },
                        convert = { _, _ ->
                            val inner = singleColumnResultSet(listOf("inside"), "label")
                            KronosResultMappers.toList(inner, task, genericContext()) { it.get<String>(1) }.single()
                        }
                    ))
                } else registration?.close()
                assertEquals(decoded, row.get<String>("label"))
                decoded
            }
            assertEquals(listOf("one", "inside", "three"), rows)
            assertFailsWith<IllegalStateException> { requireNotNull(previous).get<String>(1) }
            verify(exactly = 3) { result.getObject(1) }
        } finally {
            registration?.close()
        }
    }

    /**
     * Project a whole ordered join through positional reads, like a generated
     * DTO mapper. Metadata belongs to the cursor, raw values belong to one
     * row, and a previous callback cannot observe the cursor's next row.
     */
    @Test
    fun constructorMapperReadsEachJoinLabelOnceAndEachCellInOrder() {
        val labels = listOf("id", "name", "childId", "parentId", "childName")
        val result = singleRowResultSet(*labels.map { it to 0 }.toTypedArray())
        val metadata = result.metaData
        val task = KronosAtomicQueryTask("SELECT projection", targetType = typeOf<Any?>())
        val context = genericContext()
        var row = 0
        var reads = 0
        every { result.next() } answers { ++row <= 400 }
        for (position in 1..5) {
            every { result.getObject(position) } answers {
                assertEquals(reads++ % 5 + 1, position)
                when (position) {
                    1, 4 -> (row - 1) / 4 + 1
                    2 -> "parent-${(row - 1) / 4 + 1}"
                    3 -> row
                    else -> "child-$row"
                }
            }
        }
        var retained: KronosRow? = null
        val values = KronosResultMappers.toList(result, task, context) { view ->
            if (view.rowNumber == 0) retained = view
            if (view.rowNumber == 1) assertFailsWith<IllegalStateException> { retained!!.get<Int>(1) }
            // A second read via an alias must find the same physical value.
            val id = view.get<Int>(1)
            val name = view.get<String>(2)
            val child = view.get<Int>(3)
            assertEquals(id, view.get<Int>(4))
            assertEquals("child-$child", view.get<String>(5))
            assertEquals(child, view.get<Int>("CHILDID"))
            name to child
        }
        assertEquals((1..400).map { "parent-${(it - 1) / 4 + 1}" to it }, values)
        assertEquals(400, context.returnedRows)
        assertEquals(2000, reads)
        for (position in 1..5) verify(exactly = 1) { metadata.getColumnLabel(position) }
    }

    /**
     * Two target types can read one physical value. Force the secondary cache
     * through a skipped row and a SQL NULL and check that no conversion escapes
     * its row, including a decoded null, which is still a valid cache hit.
     */
    @Test
    fun typedMapperSharesPhysicalReadsWithoutReusingPreviousValues() {
        val task = KronosAtomicQueryTask("SELECT marker", targetType = typeOf<Any?>())
        val result = singleColumnResultSet(listOf("one", null, "three"), "marker")
        var conversions = 0
        val registration = markerCodec { conversions++ }
        try {
            // The unused second cursor row must not consume a physical value.
            every { result.next() } returnsMany listOf(true, true, true, true, false)
            val rows = KronosResultMappers.toList(result, task, genericContext()) { view ->
                if (view.rowNumber == 1) return@toList "skipped"
                val raw = view.get<String?>(1)
                assertEquals(raw, view.get<String?>("marker"))
                if (raw != null) {
                    val marker = view.get<DatabaseMarker>(1)
                    assertEquals(DatabaseMarker(raw), marker)
                    assertEquals(marker, view.get<DatabaseMarker>("marker"))
                }
                raw
            }
            assertEquals(listOf("one", "skipped", null, "three"), rows)
            assertEquals(2, conversions)
            verify(exactly = 3) { result.getObject(1) }
        } finally {
            registration.close()
        }
    }

    /**
     * The cursor may cache a physical label, but a mutable projection can
     * start and stop declaring a codec target while the mapper is running.
     * Changing the map in place exercises absent, present and removed keys.
     */
    @Test
    fun mapperRechecksMutableDescriptorsEvenForRepeatedLabels() {
        val columns = mutableMapOf<String, ResultColumnMetadata>()
        val task = KronosAtomicQueryTask("SELECT marker", targetType = typeOf<Any?>(), resultColumns = columns)
        val result = singleColumnResultSet(listOf("a", "b", "c"), "marker")
        val codec = markerCodec()
        try {
            val rows = KronosResultMappers.toList(result, task, genericContext()) { row ->
                val value = row.get<Any?>("MARKER")
                if (row.rowNumber == 0) {
                    columns["marker"] = ResultColumnMetadata(typeOf<DatabaseMarker>())
                } else {
                    columns.clear()
                }
                value
            }
            assertEquals(listOf<Any?>("a", DatabaseMarker("b"), "c"), rows)
            verify(exactly = 3) { result.getObject(1) }
        } finally {
            codec.close()
        }
    }

    /** Both scalar and constructor projections must consume the real cursor even for a stale limit. */
    @Test
    fun projectionCapacityDoesNotRestrictCursorReads() {
        val expected = (1..100).toList()
        for (limit in listOf(1, Int.MAX_VALUE)) {
            val task = KronosAtomicQueryTask(
                sql = "SELECT id",
                statement = SqlQuery.Select(limit = SqlLimit.limit(limit)),
                targetType = typeOf<Int>()
            )
            val scalar = singleColumnResultSet(expected, "id")
            val projection = singleColumnResultSet(expected, "id")
            assertEquals<List<Any?>>(expected, KronosResultMappers.toList(scalar, task, genericContext()))
            val mapped = KronosResultMappers.toList(projection, task, genericContext()) { it.get<Int>("id") }
            assertEquals(expected, mapped)
            verify(exactly = 101) { scalar.next() }
            verify(exactly = 101) { projection.next() }
        }
    }

    /** Extension state is allocated on demand and stays private to a single statement. */
    @Test
    fun statementCollectionsRemainStableAndIndependent() {
        val first = genericContext()
        val other = genericContext()
        val marker = Any()
        first.attributes["plugin"] = marker
        first.generatedKeys.add(10L)
        val warning = java.sql.SQLWarning("driver")
        first.warnings.add(warning)
        assertSame(marker, first.attributes["plugin"])
        assertEquals(10L, first.generatedKeys.single())
        assertSame(warning, first.warnings.single())
        assertEquals(true, other.attributes.isEmpty())
        assertEquals(true, other.generatedKeys.isEmpty())
        assertEquals(true, other.warnings.isEmpty())
    }

    /** The first-row path must share the raw value across distinct declared Kotlin types. */
    @Test
    fun singleConstructorRowRetainsMultipleTargetConversions() {
        val task = KronosAtomicQueryTask("SELECT marker", targetType = typeOf<Any?>())
        val result = singleColumnResultSet(listOf("value", "unused"), "marker")
        var conversions = 0
        val registration = markerCodec { conversions++ }
        try {
            val mapped = KronosResultMappers.first(result, task, genericContext()) { row ->
                val marker = row.get<DatabaseMarker>(1)
                assertSame(marker, row.get<DatabaseMarker>("marker"))
                assertEquals("value", row.get<String>(1))
                marker
            }
            assertEquals(KronosRowFirstResult.Present(DatabaseMarker("value")), mapped)
            assertEquals(1, conversions)
            verify(exactly = 1) { result.next() }
            verify(exactly = 1) { result.getObject(1) }
        } finally {
            registration.close()
        }
    }

    /**
     * A new cursor row can fail conversion after a successful previous
     * row. Retrying the same target must neither return stale data nor
     * re-read the driver, and a subsequent nullable read must see SQL NULL.
     */
    @Test
    fun constructorMapperDoesNotReuseSuccessfulConversionAfterFailure() {
        val task = KronosAtomicQueryTask("SELECT id", targetType = typeOf<Any?>())
        val result = singleColumnResultSet(listOf(1, null, 3), "id")
        val rows = KronosResultMappers.toList(result, task, genericContext()) { row ->
            if (row.rowNumber == 1) {
                assertFails { row.get<Any>(1) }
                assertFails { row.get<Any>("id") }
                row.get<Any?>(1)
            } else {
                row.get<Any>(1)
            }
        }
        assertEquals(listOf<Any?>(1, null, 3), rows)
        verify(exactly = 3) { result.getObject(1) }
    }

    /**
     * Dense assignment binds its layout once but must observe changes
     * to physical readers inside the cursor, including a handled NULL.
     * A hundred rows cross the duplicate-detection threshold as well.
     */
    @Test
    fun denseEntityReadHonorsNewPhysicalReaderAfterTheFirstRow() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            val context = genericContext()
            val result = singleColumnResultSet((1..100).toList(), "id")
            var index = 0
            every { result.next() } answers {
                index++
                if (index == 2) {
                    context.config.columnMappers.register(KronosPhysicalValueReader { _, _, _ ->
                        KronosPhysicalReadResult.Handled(if (index == 2) null else index * 2)
                    })
                }
                index <= 100
            }
            val rows = KronosResultMappers.toKPojoList(result, type, context)
            assertEquals(listOf(1, null) + (3..100).map { it * 2 }, rows.map { (it as JdbcMappedPojo).id })
            assertEquals(100, context.returnedRows)
            verify(exactly = 1) { result.getObject(1) }
        } finally {
            factory.close()
        }
    }

    /** A failed getObject has no physical result to reuse. A successful retry must be shared. */
    @Test
    fun mapperRetriesPhysicalFailureWithoutReturningPreviousRow() {
        val task = KronosAtomicQueryTask("SELECT id", targetType = typeOf<Any?>())
        val result = singleColumnResultSet(listOf(10, 20), "id")
        var reads = 0
        every { result.getObject(1) } answers {
            when (++reads) {
                1 -> 10
                2 -> throw SQLException("temporary read failure")
                else -> 20
            }
        }
        val values = KronosResultMappers.toList(result, task, genericContext()) { row ->
            if (row.rowNumber == 1) assertFailsWith<SQLException> { row.get<Int>(1) }
            val value = row.get<Int>(1)
            assertEquals(value, row.get<Int>("id"))
            value
        }
        assertEquals(listOf(10, 20), values)
        assertEquals(3, reads)
    }

    /** A task may provide a new descriptor map on every row, even if the first map is empty. */
    @Test
    fun customTaskCanReplaceProjectionMetadataBetweenRows() {
        val base = KronosAtomicQueryTask("SELECT marker", targetType = typeOf<Any?>())
        var calls = 0
        val task = object : KAtomicQueryTask by base {
            override val resultColumns: Map<String, ResultColumnMetadata>
                get() = if (++calls == 2) mapOf("marker" to ResultColumnMetadata(typeOf<DatabaseMarker>()))
                else emptyMap()
        }
        val registration = markerCodec()
        try {
            val result = singleColumnResultSet(listOf("a", "b", "c"), "marker")
            val values = KronosResultMappers.toList(result, task, genericContext()) { it.get<Any?>(1) }
            assertEquals(listOf<Any?>("a", DatabaseMarker("b"), "c"), values)
            assertEquals(3, calls)
        } finally {
            registration.close()
        }
    }

    /**
     * The same positional mapper must work for a primary-key hit and miss.
     * Ignore hidden sort columns and never inspect a second physical row.
     */
    @Test
    fun lookupHitAndMissConsumeOnlyTheFirstVisibleProjection() {
        val task = KronosAtomicQueryTask("SELECT id, name, hidden", targetType = typeOf<Any?>())
        val hit = singleRowResultSet("id" to 11, "name" to "eleven", "hidden" to 42)
        every { hit.next() } returnsMany listOf(true, true, false)
        val miss = mockk<ResultSet>()
        every { miss.next() } returns false
        val mapper: (KronosRow) -> Pair<Int, String> = { it.get<Int>(1) to it.get<String>(2) }
        val context = genericContext()
        assertEquals(KronosRowFirstResult.Present(11 to "eleven"), KronosResultMappers.first(hit, task, context, mapper))
        assertEquals(1, context.returnedRows)
        assertEquals(KronosRowFirstResult.Empty, KronosResultMappers.first(miss, task, context, mapper))
        assertEquals(0, context.returnedRows)
        verify(exactly = 1) { hit.next() }
        verify(exactly = 0) { hit.getObject(3) }
        verify(exactly = 1) { miss.next() }
        verify(exactly = 0) { miss.metaData }
    }

    /** SQL COUNT produces one non-null row even when no source record matches. Preserve BIGINT width. */
    @Test
    fun countReadsExactlyOneLongEvenForZeroAndLargeValues() {
        val task = KronosAtomicQueryTask("SELECT COUNT(*)", targetType = typeOf<Long>())
        for (expected in listOf(0L, Int.MAX_VALUE.toLong() + 1)) {
            val result = singleColumnResultSet(listOf(expected, -1L), "childCount")
            val context = genericContext()
            assertEquals(expected, KronosResultMappers.first(result, task, context))
            assertEquals(1, context.returnedRows)
            verify(exactly = 1) { result.next() }
            verify(exactly = 1) { result.getObject(1) }
        }
    }

    /**
     * Share only the task. All four cursors overlap while their first row is
     * live and read distinct ranges. Positional reads must leave the extra
     * cursor key untouched and must preserve the ordered groups of children.
     */
    @Test
    fun concurrentJoinCursorsKeepIndependentPhysicalValues() {
        val task = KronosAtomicQueryTask("SELECT joined", targetType = typeOf<Any?>())
        val barrier = CyclicBarrier(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            // Configure mocks before scheduling workers to keep recording outside concurrent calls.
            val fixtures = List(4) { worker ->
                val result = singleRowResultSet(
                    "id" to 0, "name" to "", "childId" to 0, "parentId" to 0, "childName" to "", "hidden" to 0
                )
                var index = -1
                every { result.next() } answers { ++index < 400 }
                every { result.getObject(1) } answers { worker * 100 + index / 4 }
                every { result.getObject(2) } answers { "parent-${worker * 100 + index / 4}" }
                every { result.getObject(3) } answers { worker * 400 + index }
                every { result.getObject(4) } answers { worker * 100 + index / 4 }
                every { result.getObject(5) } answers { "child-${worker * 400 + index}" }
                result
            }
            val futures = fixtures.map { result ->
                pool.submit<List<Pair<Int, Int>>> {
                    KronosResultMappers.toList(result, task, genericContext()) { row ->
                        val parent = row.get<Int>(1)
                        if (row.rowNumber == 0) barrier.await(30, TimeUnit.SECONDS)
                        assertEquals("parent-$parent", row.get<String>(2))
                        val child = row.get<Int>(3)
                        assertEquals(parent, row.get<Int>(4))
                        assertEquals("child-$child", row.get<String>(5))
                        parent to child
                    }
                }
            }
            futures.forEachIndexed { worker, future ->
                val rows = future.get(60, TimeUnit.SECONDS)
                assertEquals(List(400) { (worker * 100 + it / 4) to (worker * 400 + it) }, rows)
                val result = fixtures[worker]
                for (position in 1..5) verify(exactly = 400) { result.getObject(position) }
                verify(exactly = 0) { result.getObject(6) }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Matching must prefer exact case while duplicate labels remain readable by position. */
    @Test
    fun typedMapperPreservesExactLabelsAndReportsAmbiguousFallbacks() {
        val task = KronosAtomicQueryTask("SELECT aliases", targetType = typeOf<Any?>())
        val result = singleRowResultSet("id" to 1, "id" to 2, "ID" to 3)
        val row = KronosResultMappers.first(result, task, genericContext()) {
            assertFailsWith<IllegalArgumentException> { it.get<Int>("id") }
            assertFailsWith<IllegalArgumentException> { it.get<Int>("Id") }
            it.get<Int>("ID") to it.get<Int>(2)
        }
        assertEquals(KronosRowFirstResult.Present(3 to 2), row)
        verify(exactly = 0) { result.getObject(1) }
    }

    @Test
    fun `row mapper first uses codecs once and preserves empty versus nullable results`() {
        var conversions = 0
        val registration = markerCodec { conversions++ }
        try {
            val task = KronosAtomicQueryTask(
                sql = "SELECT marker FROM user",
                targetType = typeOf<Any?>(),
                resultColumns = mapOf(
                    "marker" to ResultColumnMetadata(typeOf<DatabaseMarker>(), columnLabel = "marker")
                )
            )
            val resultSet = singleColumnResultSet(listOf("first", "second"), "marker")

            val first = KronosResultMappers.first(resultSet, task, genericContext()) { row ->
                listOf(row.get<DatabaseMarker>("marker"), row.get<DatabaseMarker>(1))
            }

            assertEquals(
                KronosRowFirstResult.Present(
                    listOf(DatabaseMarker("first"), DatabaseMarker("first"))
                ),
                first
            )
            assertEquals(1, conversions)
            verify(exactly = 1) { resultSet.next() }
            verify(exactly = 1) { resultSet.getObject(1) }

            val nullableResultSet = singleColumnResultSet(listOf("first"), "marker")
            val nullableFirst: KronosRowFirstResult<String?> =
                KronosResultMappers.first(nullableResultSet, task, genericContext()) { null }
            assertEquals(KronosRowFirstResult.Present<String?>(null), nullableFirst)

            val emptyResultSet = mockk<ResultSet>()
            every { emptyResultSet.next() } returns false
            assertEquals(
                KronosRowFirstResult.Empty,
                KronosResultMappers.first(emptyResultSet, task, genericContext()) { null as String? }
            )
        } finally {
            registration.close()
        }
    }

    @Test
    fun `row mapper invalidates retained rows after normal and exceptional callbacks`() {
        val task = KronosAtomicQueryTask(
            sql = "SELECT marker FROM user",
            targetType = typeOf<Any?>(),
            resultColumns = mapOf(
                "marker" to ResultColumnMetadata(typeOf<String>(), columnLabel = "marker")
            )
        )
        var retainedRow: KronosRow? = null

        KronosResultMappers.toList(
            singleColumnResultSet(listOf("first"), "marker"),
            task,
            genericContext()
        ) { row ->
            retainedRow = row
            assertEquals("first", row.get<String>("marker"))
            assertEquals(0, row.rowNumber)
        }

        val completedRow = requireNotNull(retainedRow)
        assertEquals(
            "KronosRow is only valid while its mapper is running",
            assertFailsWith<IllegalStateException> { completedRow.get<String>("marker") }.message
        )
        assertEquals(
            "KronosRow is only valid while its mapper is running",
            assertFailsWith<IllegalStateException> { completedRow.rowNumber }.message
        )

        var failedRow: KronosRow? = null
        val mapperFailure = assertFailsWith<IllegalStateException> {
            KronosResultMappers.toList(
                singleColumnResultSet(listOf("second"), "marker"),
                task,
                genericContext()
            ) { row ->
                failedRow = row
                row.get<String>("marker")
                error("mapper failure")
            }
        }
        assertEquals("mapper failure", mapperFailure.message)
        assertEquals(
            "KronosRow is only valid while its mapper is running",
            assertFailsWith<IllegalStateException> { requireNotNull(failedRow).get<String>("marker") }.message
        )
        assertEquals(
            "KronosRow is only valid while its mapper is running",
            assertFailsWith<IllegalStateException> { requireNotNull(failedRow).rowNumber }.message
        )
    }

    @Test
    fun `KPojo result mapping rejects a factory that reuses an instance`() {
        val singleton = JdbcMappedPojo()
        val codec = markerCodec()
        val factory = Kronos.registerKPojoFactory(
            typeOf<JdbcMappedPojo>(),
            KPojoFactory { singleton }
        )
        try {
            val exception = assertFailsWith<InvalidKPojoFactoryResult> {
                KronosResultMappers.toList(
                    singleColumnResultSet(listOf("first", "second"), "marker"),
                    typeOf<JdbcMappedPojo>(),
                    genericContext()
                )
            }

            assertEquals(typeOf<JdbcMappedPojo>(), exception.targetType)
            assertEquals(typeOf<JdbcMappedPojo>(), exception.actualType)
        } finally {
            factory.close()
            codec.close()
        }
    }

    /**
     * Oracle requires a trailing LONG to be fetched even when the scalar consumes
     * only the ordinary first column. Read each cell once, in the required order,
     * and keep a bounded fetch from advancing the cursor to another row.
     */
    @Test
    fun scalarReadsTrailingLongBeforeOrdinaryFirstColumn() {
        val result = singleRowResultSet("name" to "first", "payload" to "trailing")
        val metadata = result.metaData
        every { metadata.getColumnTypeName(2) } returns "LONG"
        every { metadata.getColumnType(2) } returns Types.LONGVARCHAR
        val context = oracleContext()
        context.config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST

        // Column 1 must still use the normal physical readers after the LONG prefetch.
        val values = KronosResultMappers.toObjectList(result, typeOf<String>(), context, maxRows = 1)
        assertEquals(listOf("first"), values)
        verifyOrder {
            result.getObject(2)
            metadata.getColumnLabel(1)
            result.getObject(1)
        }
        verify(exactly = 1) { result.next() }
        verify(exactly = 1) { result.getObject(1) }
        verify(exactly = 1) { result.getObject(2) }
    }

    /** A prefetched SQL NULL is a value for its current row, never the next row. */
    @Test
    fun scalarLongPrefetchFollowsEachCursorAdvance() {
        val result = singleColumnResultSet(listOf("first", null, "last"), "payload")
        val metadata = result.metaData
        every { metadata.getColumnTypeName(1) } returns "LONG"
        every { metadata.getColumnType(1) } returns Types.LONGVARCHAR
        val context = oracleContext()
        context.config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST
        val values = KronosResultMappers.toObjectList(result, typeOf<String?>(), context)
        assertEquals(listOf("first", null, "last"), values)
        verify(exactly = 3) { result.getObject(1) }
    }

    @Test
    fun `Oracle LONG override is physically read once then decoded once`() {
        var conversions = 0
        val registration = markerCodec { conversions++ }
        try {
            val metaData = mockk<ResultSetMetaData>()
            every { metaData.columnCount } returns 1
            every { metaData.getColumnLabel(1) } returns "payload"
            every { metaData.getColumnTypeName(1) } returns "LONG"
            every { metaData.getColumnType(1) } returns Types.LONGVARCHAR
            val resultSet = mockk<ResultSet>()
            every { resultSet.metaData } returns metaData
            every { resultSet.next() } returnsMany listOf(true, false)
            every { resultSet.getObject(1) } returns "raw-long"
            val context = oracleContext().also {
                it.config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST
            }
            val task = KronosAtomicQueryTask(
                sql = "SELECT payload",
                targetType = typeOf<Map<String, Any?>>(),
                resultColumns = mapOf(
                    "payload" to ResultColumnMetadata(typeOf<DatabaseMarker>(), columnLabel = "payload")
                )
            )

            val rows = KronosResultMappers.toList(resultSet, task, context)

            assertEquals(listOf(mapOf("payload" to DatabaseMarker("raw-long"))), rows)
            assertEquals(1, conversions)
            verify(exactly = 1) { resultSet.getObject(1) }
        } finally {
            registration.close()
        }
    }

    @Test
    fun `DM8 LONG override is read before preceding columns`() {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 2
        every { metaData.getColumnLabel(1) } returns "id"
        every { metaData.getColumnLabel(2) } returns "payload"
        every { metaData.getColumnTypeName(1) } returns "INT"
        every { metaData.getColumnTypeName(2) } returns "LONG"
        every { metaData.getColumnType(1) } returns Types.INTEGER
        every { metaData.getColumnType(2) } returns Types.LONGVARCHAR
        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData
        every { resultSet.next() } returnsMany listOf(true, false)
        every { resultSet.getObject(1) } returns 7
        every { resultSet.getObject(2) } returns "raw-long"
        val context = dm8Context().also {
            it.config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST
        }

        val rows = KronosResultMappers.toList(
            resultSet,
            KronosAtomicQueryTask("SELECT id, payload", targetType = typeOf<Map<String, Any?>>()),
            context
        )

        assertEquals(listOf(mapOf("id" to 7, "payload" to "raw-long")), rows)
        verifyOrder {
            resultSet.getObject(2)
            resultSet.getObject(1)
        }
        verify(exactly = 1) { resultSet.getObject(2) }
    }

    @Test
    fun `custom vendor reader remains a physical extension for raw Map results`() {
        val readers = KronosColumnMapperRegistry.defaults().apply {
            registerVendorReader(KronosVendorValueReader { _, _, value, _ ->
                (value as? VendorPayload)?.text
            })
        }
        val context = genericContext(KronosJdbcConfig(
            DBType.H2,
            "H2",
            "jdbc:h2:mem:test",
            "H2",
            columnMappers = readers
        ))
        val task = KronosAtomicQueryTask(
            sql = "SELECT payload",
            targetType = typeOf<Map<String, Any?>>()
        )

        val rows = KronosResultMappers.toList(
            singleColumnResultSet(listOf(VendorPayload("physical")), "payload"),
            task,
            context
        )

        assertEquals(listOf(mapOf("payload" to "physical")), rows)
    }

    /**
     * A driver callback can register a vendor reader for the current value and
     * a physical reader for later values. Neither registry can be frozen for
     * the cursor. A handled SQL NULL must not fall through to the driver.
     */
    @Test
    fun readerRegistrationDuringScalarFetchUsesTheRightSnapshot() {
        val context = genericContext()
        val readers = context.config.columnMappers
        val result = singleColumnResultSet(listOf("a", "b", "c"), "value")
        var fetched = 0
        every { result.getObject(1) } answers {
            if (++fetched == 2) {
                // The second value has passed physical dispatch but not vendor normalization.
                readers.registerVendorReader({ _, _, value, _ -> "vendor:$value" }, prepend = false)
                readers.register(KronosPhysicalValueReader { _, _, _ ->
                    KronosPhysicalReadResult.Handled(null)
                }, prepend = false)
            }
            "raw$fetched"
        }
        val values = KronosResultMappers.toList(result, typeOf<String?>(), context)
        assertEquals(listOf<Any?>("raw1", "vendor:raw2", null), values)
        assertEquals(2, fetched)
        assertEquals(3, context.returnedRows)
    }

    /**
     * PostgreSQL installs a PGobject normalizer even when a default one exists.
     * A driver callback can still append a reader for the current plain String,
     * and reader changes must stay local to the statement snapshot.
     */
    @Test
    fun postgresPlainValuesRespectVendorRegistrationDuringFetch() {
        val config = KronosJdbcConfig(DBType.Postgres, "PostgreSQL", "jdbc:postgresql:test", "PostgreSQL")
        PostgresJdbcPlugin.customize(config)
        val context = genericContext(config.snapshot())
        val result = singleColumnResultSet(listOf("a", "b", "c"), "name")
        var fetched = 0
        every { result.getObject(1) } answers {
            // A plain value read after a PGobject must observe even an appended reader.
            when (++fetched) {
                1 -> PGobject("first")
                2 -> "second"
                else -> {
                    context.config.columnMappers.registerVendorReader({ _, _, value, _ -> "custom:$value" }, prepend = false)
                    "third"
                }
            }
        }
        val values = KronosResultMappers.toList(result, typeOf<String>(), context)
        assertEquals(listOf("first", "second", "custom:third"), values)
        assertEquals("original", config.columnMappers.readJdbcValue(singleRowResultSet("name" to "original"), 1, context))
    }

    /**
     * A manually implemented entity never gives up its setter to the dense position
     * hint. The first row and the subsequent physical reads must agree on SQL NULL
     * and still return distinct instances from the registered factory.
     */
    @Test
    fun denseDriverRowsKeepManualSetters() {
        val type = typeOf<JdbcMappedPojo>()
        val factory = Kronos.registerKPojoFactory(type, KPojoFactory { JdbcMappedPojo() })
        try {
            val cursor = singleColumnResultSet(listOf(1, 2, null), "id")
            val metadata = cursor.metaData
            every { metadata.getColumnType(1) } returns java.sql.Types.INTEGER
            every { cursor.getInt(1) } returnsMany listOf(2, 0)
            every { cursor.wasNull() } returns true
            val db = KronosJdbcConfig(DBType.Postgres, "PostgreSQL", "jdbc:test", "PostgreSQL JDBC Driver")
            val rows = KronosResultMappers.toKPojoList(cursor, type, genericContext(db))
            assertEquals(listOf(1, 2, null), rows.map { (it as JdbcMappedPojo).id })
            verify(exactly = 2) { cursor.getInt(1) }
        } finally {
            factory.close()
        }
    }

    /** A distinct JDBC string only affects the setter label, not the physical position. */
    @Test
    fun denseLayoutPreservesSetterIdentityBeforeAndAfterAlias() {
        val columns = JdbcEntityColumns(3)
        val names = listOf("id", "name", "age")
        val labels = listOf("id", String("name".toCharArray()), "age")
        for (i in names.indices) {
            columns.bind(i + 1, names[i], ResultColumnMetadata(typeOf<String?>(), columnLabel = labels[i]))
        }
        assertEquals(true, columns.isDense)
        var visited = 0
        columns.forEachDense { position, setter, descriptor ->
            assertEquals(++visited, position)
            assertSame(names[position - 1], setter)
            assertSame(labels[position - 1], descriptor.columnLabel)
        }
        assertEquals(3, visited)
    }

    /** A repeated runtime type does not authorize skipping the logical map descriptor. */
    @Test
    fun mapCursorKeepsDecodingAfterRepeatedPhysicalClasses() {
        val result = singleColumnResultSet(listOf(1, 2, 3, null, 5), "id")
        val task = KronosAtomicQueryTask(
            sql = "SELECT id FROM people",
            targetType = typeOf<Map<String, Any?>>(),
            resultColumns = mapOf("id" to ResultColumnMetadata(typeOf<Long?>(), columnLabel = "id"))
        )
        val rows = KronosResultMappers.toList(result, task, genericContext())
        assertEquals(listOf(1L, 2L, 3L, null, 5L), rows.map { (it as Map<*, *>)["id"] })
        verify(exactly = 5) { result.getObject(1) }
    }

    /** Recheck both the runtime class and reader registrations after every driver call. */
    @Test
    fun mapCursorDistinguishesTimestampSubclassAndLateReader() {
        val xml = mockk<SQLXML>()
        every { xml.string } returns "<payload/>"
        val timestamp = java.sql.Timestamp(0L)
        val subclass = object : java.sql.Timestamp(0L), SQLXML by xml {}
        val context = genericContext()
        val result = singleColumnResultSet(List(6) { timestamp }, "payload")
        var count = 0
        every { result.getObject(1) } answers {
            when (++count) {
                4 -> subclass
                5 -> null
                6 -> {
                    context.config.columnMappers.registerVendorReader({ _, _, _, _ -> "registered" }, prepend = false)
                    timestamp
                }
                else -> timestamp
            }
        }
        val rows = KronosResultMappers.toList(result, typeOf<Map<String, Any?>>(), context)
        val values = rows.map { (it as Map<*, *>)["payload"] }
        assertEquals(listOf(timestamp, timestamp, timestamp, "<payload/>", null, "registered"), values)
        assertEquals(6, count)
    }

    /** On an explicitly supplied registry the plugin must still prepend PGobject handling. */
    @Test
    fun postgresPluginPreservesCustomRegistryPriority() {
        val readers = KronosColumnMapperRegistry()
        readers.registerVendorReader({ _, _, _, _ -> "fallback" })
        val config = KronosJdbcConfig(DBType.Postgres, "PostgreSQL", "jdbc:postgresql:test", "PostgreSQL", columnMappers = readers)
        PostgresJdbcPlugin.customize(config)
        val result = singleColumnResultSet(listOf(PGobject("unwrapped"), PGobject(null), "plain"), "name")
        val values = KronosResultMappers.toList(result, typeOf<String>(), genericContext(config))
        assertEquals(listOf("unwrapped", "fallback", "fallback"), values)
    }

    /** Driver-specific date subclasses can expose a LOB. Only exact date classes are plain values. */
    @Test
    fun timestampSubclassCanStillProvideXml() {
        val xml = mockk<SQLXML>()
        every { xml.string } returns "<payload/>"
        val timestamp = object : java.sql.Timestamp(0L), SQLXML by xml {}
        val result = singleRowResultSet("payload" to timestamp)
        assertEquals("<payload/>", KronosColumnMapperRegistry.defaults().readJdbcValue(result, 1, genericContext()))
    }

    /** Appending a reader must disable the generic driver shortcut even on a copied registry. */
    @Test
    fun appendedPhysicalReaderCanHandleNullOnGenericDriver() {
        val source = KronosColumnMapperRegistry.defaults()
        val copy = source.copy()
        val row = singleRowResultSet("value" to 42)
        val context = genericContext()
        copy.register(KronosPhysicalValueReader { _, _, _ -> KronosPhysicalReadResult.Handled(null) }, prepend = false)
        assertEquals(42, source.readJdbcValue(row, 1, context))
        assertEquals(null, copy.readJdbcValue(row, 1, context))
    }

    /** A copied default registry can acquire custom scalar handling without affecting its source. */
    @Test
    fun `appended vendor readers can normalize plain values`() {
        val source = KronosColumnMapperRegistry.defaults()
        val copy = source.copy()
        val context = genericContext()
        val row = singleRowResultSet("value" to 42)
        copy.registerVendorReader({ _, _, value, _ -> value.toString() }, prepend = false)
        assertEquals(42, source.readJdbcValue(row, 1, context))
        assertEquals("42", copy.readJdbcValue(row, 1, context))
    }

    @Test
    fun `physical reader runs before Oracle fallback and can handle null`() {
        val readers = KronosColumnMapperRegistry.defaults().apply {
            register(KronosPhysicalValueReader { _, position, _ ->
                if (position == 1) {
                    KronosPhysicalReadResult.Handled(null)
                } else {
                    KronosPhysicalReadResult.NotHandled
                }
            })
        }
        val context = oracleContext(KronosJdbcConfig(
            DBType.Oracle,
            "Oracle",
            "jdbc:oracle:thin:@localhost:1521/FREEPDB1",
            "Oracle JDBC",
            columnMappers = readers
        ))
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.getColumnType(1) } returns Types.NUMERIC
        every { metaData.getColumnTypeName(1) } returns "NUMBER"
        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData

        val value = readers.readJdbcValue(resultSet, 1, context)

        assertEquals(null, value)
        verify(exactly = 0) { resultSet.getBigDecimal(1) }
        verify(exactly = 0) { resultSet.getObject(1) }
    }

    @Test
    fun `Oracle LONG RAW remains physical for untyped Map results`() {
        val bytes = byteArrayOf(1, 2, 3)
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 1
        every { metaData.getColumnLabel(1) } returns "payload"
        every { metaData.getColumnTypeName(1) } returns "LONG RAW"
        val resultSet = mockk<ResultSet>()
        every { resultSet.metaData } returns metaData
        every { resultSet.next() } returnsMany listOf(true, false)
        every { resultSet.getObject(1) } returns bytes
        val context = oracleContext().also {
            it.config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST
        }

        val rows = KronosResultMappers.toList(
            resultSet,
            KronosAtomicQueryTask("SELECT payload", targetType = typeOf<Map<String, Any?>>()),
            context
        )

        assertContentEquals(bytes, (rows.single() as Map<*, *>)["payload"] as ByteArray)
        verify(exactly = 1) { resultSet.getObject(1) }
    }

    @Test
    fun `physical reader preserves LOB SQLXML and PGobject normalization`() {
        val clob = mockk<Clob>()
        every { clob.characterStream } returns StringReader("clob-text")
        val blob = mockk<Blob>()
        every { blob.binaryStream } returns ByteArrayInputStream(byteArrayOf(1, 2, 3))
        val sqlxml = mockk<SQLXML>()
        every { sqlxml.string } returns "<value>sqlxml</value>"
        val pgobject = PGobject("json-value")
        val resultSet = mockk<ResultSet>()
        every { resultSet.getObject(1) } returns clob
        every { resultSet.getObject(2) } returns blob
        every { resultSet.getObject(3) } returns sqlxml
        every { resultSet.getObject(4) } returns pgobject
        val context = genericContext()

        val values = (1..4).map { position ->
            context.config.columnMappers.readJdbcValue(resultSet, position, context)
        }

        assertEquals("clob-text", values[0])
        assertContentEquals(byteArrayOf(1, 2, 3), values[1] as ByteArray)
        assertEquals("<value>sqlxml</value>", values[2])
        assertEquals("json-value", values[3])
    }

    private fun numberResultSet(value: BigDecimal, label: String): ResultSet {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 1
        every { metaData.getColumnLabel(1) } returns label
        every { metaData.getColumnTypeName(1) } returns "NUMBER"
        every { metaData.getPrecision(1) } returns 10
        every { metaData.getScale(1) } returns 0

        return mockk<ResultSet>().also { resultSet ->
            every { resultSet.metaData } returns metaData
            every { resultSet.next() } returnsMany listOf(true, false)
            every { resultSet.getBigDecimal(1) } returns value
        }
    }

    private fun singleColumnResultSet(values: List<Any?>, label: String): ResultSet {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns 1
        every { metaData.getColumnLabel(1) } returns label
        every { metaData.getColumnTypeName(1) } returns "VARCHAR"
        every { metaData.getColumnType(1) } returns Types.VARCHAR
        return mockk<ResultSet>().also { resultSet ->
            every { resultSet.metaData } returns metaData
            every { resultSet.next() } returnsMany (List(values.size) { true } + false)
            every { resultSet.getObject(1) } returnsMany values
        }
    }

    private fun singleRowResultSet(vararg columns: Pair<String, Any?>): ResultSet {
        val metaData = mockk<ResultSetMetaData>()
        every { metaData.columnCount } returns columns.size
        columns.forEachIndexed { index, (label, _) ->
            every { metaData.getColumnLabel(index + 1) } returns label
            every { metaData.getColumnTypeName(index + 1) } returns "VARCHAR"
            every { metaData.getColumnType(index + 1) } returns Types.VARCHAR
        }
        return mockk<ResultSet>().also { resultSet ->
            every { resultSet.metaData } returns metaData
            every { resultSet.next() } returnsMany listOf(true, false)
            columns.forEachIndexed { index, (_, value) ->
                every { resultSet.getObject(index + 1) } returns value
            }
        }
    }

    private fun markerCodec(onConvert: () -> Unit = {}) = Kronos.registerValueCodec(valueCodec(
        supports = { _, context ->
            context.direction == ValueCodecDirection.DECODE &&
                context.origin == ValueCodecOrigin.DATABASE &&
                context.targetType in setOf(typeOf<DatabaseMarker>(), typeOf<DatabaseMarker?>())
        },
        convert = { value, _ ->
            onConvert()
            DatabaseMarker(value.toString())
        }
    ))

    private fun genericContext(
        config: KronosJdbcConfig = KronosJdbcConfig(DBType.H2, "H2", "jdbc:h2:mem:test", "H2")
    ) = KronosStatementContext(
        originalSql = "SELECT value",
        jdbcSql = "SELECT value",
        params = emptyList(),
        parameterNames = emptyList(),
        operationType = KOperationType.SELECT,
        dbType = config.dbType,
        databaseProductName = config.databaseProductName,
        config = config
    )

    private fun oracleContext(
        config: KronosJdbcConfig = KronosJdbcConfig(
            DBType.Oracle,
            "Oracle",
            "jdbc:oracle:thin:@localhost:1521/FREEPDB1",
            "Oracle JDBC"
        )
    ) = KronosStatementContext(
        originalSql = "SELECT id FROM kt_integration_user",
        jdbcSql = "SELECT id FROM kt_integration_user",
        params = emptyList(),
        parameterNames = emptyList(),
        operationType = KOperationType.SELECT,
        dbType = DBType.Oracle,
        databaseProductName = "Oracle",
        config = config
    )

    private fun dm8Context(
        config: KronosJdbcConfig = KronosJdbcConfig(
            DBType.DM8,
            "DM DBMS",
            "jdbc:dm://localhost:5236",
            "DM JDBC"
        )
    ) = KronosStatementContext(
        originalSql = "SELECT id FROM kt_integration_user",
        jdbcSql = "SELECT id FROM kt_integration_user",
        params = emptyList(),
        parameterNames = emptyList(),
        operationType = KOperationType.SELECT,
        dbType = DBType.DM8,
        databaseProductName = "DM DBMS",
        config = config
    )
}

private data class DatabaseMarker(val value: String)

private data class VendorPayload(val text: String)

private typealias NullableJdbcStatusMap = Map<String?, JdbcStatus>

private class JdbcStringMap : Map<String, Any?> by emptyMap()

private class JdbcReorderedMap<V, K> : Map<K, V> by emptyMap<K, V>()

internal enum class JdbcStatus {
    READY,
    ARCHIVED
}

private class JdbcMappedPojo : KPojo {
    override var __kType: KType = typeOf<JdbcMappedPojo>()
    override var __columns: MutableList<Field> = mutableListOf(
        Field("id", "id", kType = typeOf<Int?>()),
        Field("marker", "marker", kType = typeOf<DatabaseMarker?>())
    )

    var id: Int? = null
    var marker: DatabaseMarker? = null

    override fun set(name: String, value: Any?) {
        when (name) {
            "id" -> id = value as Int?
            "marker" -> marker = value as DatabaseMarker?
        }
    }
}

private interface JdbcIndirectKPojo : KPojo

private class JdbcIndirectMappedPojo : JdbcIndirectKPojo {
    override var __kType: KType = typeOf<JdbcIndirectMappedPojo>()
    override var __columns: MutableList<Field> = mutableListOf(
        Field("id", "id", kType = typeOf<Int?>())
    )

    var id: Int? = null

    override fun set(name: String, value: Any?) {
        if (name == "id") id = value as Int?
    }
}

private class JdbcProjectionPojo : KPojo {
    override var __kType: KType = typeOf<JdbcProjectionPojo>()
    override var __columns: MutableList<Field> = mutableListOf(
        Field("statusAlias", "statusAlias", kType = typeOf<JdbcStatus?>()),
        Field("statusesAlias", "statusesAlias", kType = typeOf<List<JdbcStatus>?>()),
        Field("createdAlias", "createdAlias", kType = typeOf<LocalDateTime?>())
    )

    var statusAlias: JdbcStatus? = null
    var statusesAlias: List<JdbcStatus>? = null
    var createdAlias: LocalDateTime? = null

    @Suppress("UNCHECKED_CAST")
    override fun set(name: String, value: Any?) {
        when (name) {
            "statusAlias" -> statusAlias = value as JdbcStatus?
            "statusesAlias" -> statusesAlias = value as List<JdbcStatus>?
            "createdAlias" -> createdAlias = value as LocalDateTime?
        }
    }
}

private data class JdbcAggregateProjectionValues(
    val totalAmount: Int?,
    val statusHistory: List<JdbcStatus>?
)

private class JdbcAggregateProjectionPojo : KPojo {
    override var __kType: KType = typeOf<JdbcAggregateProjectionPojo>()
    override var __columns: MutableList<Field> = mutableListOf(
        Field("total_amount", "totalAmount", kType = typeOf<Int?>()),
        Field("status_history", "statusHistory", kType = typeOf<List<JdbcStatus>?>())
    )

    var totalAmount: Int? = null
    var statusHistory: List<JdbcStatus>? = null

    @Suppress("UNCHECKED_CAST")
    override fun set(name: String, value: Any?) {
        when (name) {
            "totalAmount" -> totalAmount = value as Int?
            "statusHistory" -> statusHistory = value as List<JdbcStatus>?
        }
    }
}
