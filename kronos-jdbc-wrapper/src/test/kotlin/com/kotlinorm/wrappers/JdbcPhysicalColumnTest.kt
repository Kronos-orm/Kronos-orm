/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.interfaces.KronosRow
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLFeatureNotSupportedException
import java.sql.Types
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class JdbcPhysicalColumnTest {
    private fun context(db: DBType = DBType.Mysql, driver: String = "MySQL Connector/J") = KronosStatementContext(
        originalSql = "SELECT n", jdbcSql = "SELECT n", params = emptyList(),
        parameterNames = emptyList(), operationType = KOperationType.SELECT,
        dbType = db, databaseProductName = db.name,
        config = KronosJdbcConfig(db, db.name, "jdbc:test", driver)
    )

    /** Leave all getter calls unstubbed so unplanned column reads fail immediately. */
    private fun cursor(): Pair<ResultSet, ResultSetMetaData> {
        val driver = mockk<ResultSetMetaData>()
        every { driver.columnCount } returns 1
        every { driver.getColumnLabel(1) } returns "n"
        val result = mockk<ResultSet>()
        every { result.metaData } returns driver
        every { result.next() } returnsMany listOf(true, true, true, false)
        return result to driver
    }

    /**
     * A nested query owns a separate cursor. Reentering this cursor cannot
     * replace the active row's prefetch or let a captured callback view observe
     * a subsequent row, even after the original callback throws.
     */
    @Test
    fun publicRowDetachesOnFailureAndRejectsReentry() {
        val (result, _) = cursor()
        val (nestedResult, _) = cursor()
        val outer = JdbcMapperCursor(result, context(DBType.Oracle, "Oracle JDBC"))
        val inner = JdbcMapperCursor(nestedResult, context(DBType.Oracle, "Oracle JDBC"))
        val first = KronosResultMappers.RowReadState(mapOf(1 to 4097))
        val second = KronosResultMappers.RowReadState(mapOf(1 to null))
        lateinit var captured: KronosRow
        val failure = IllegalArgumentException("stop")

        val thrown = assertFailsWith<IllegalArgumentException> {
            outer.map<Unit>(0, first, emptyMap()) { row ->
                captured = row
                assertFailsWith<IllegalStateException> {
                    outer.map<Unit>(1, second, emptyMap()) { throw AssertionError("unexpected recursive callback") }
                }
                inner.map(0, second, emptyMap()) { nested ->
                    assertEquals(null, nested.get<Int?>(1))
                    assertEquals(4097, row.get<Int>("n"))
                }
                assertEquals(0, row.rowNumber)
                throw failure
            }
        }
        assertSame(failure, thrown)
        outer.map(1, second, emptyMap()) { row ->
            assertNotSame(captured, row)
            assertFailsWith<IllegalStateException> { captured.rowNumber }
            assertFailsWith<IllegalStateException> { captured.get<Int>("n") }
            assertEquals(1, row.rowNumber)
            assertEquals(null, row.get<Int?>(1))
        }
        verify(exactly = 0) { result.getObject(1) }
        verify(exactly = 0) { nestedResult.getObject(1) }
    }

    /**
     * A custom task may replace its sole declared column. Always use the
     * actual driver label for diagnostics, including unmatched expressions.
     */
    @Test
    fun scalarFallbackKeepsTheCurrentLogicalTypeAndDriverLabel() {
        val (result, _) = cursor()
        val declared = mutableMapOf("source" to ResultColumnMetadata(typeOf<Long>()))
        fun typeAndLabel() = result.withScalarColumn(typeOf<Any?>(), declared) { label, column, _ ->
            assertEquals("n", label)
            column?.type to column?.columnLabel
        }
        assertEquals(typeOf<Long>() to "n", typeAndLabel())
        declared["source"] = ResultColumnMetadata(typeOf<String?>())
        assertEquals(typeOf<String?>() to "n", typeAndLabel())
        // A second unrelated declaration removes the single-column fallback.
        declared["other"] = ResultColumnMetadata(typeOf<Int>())
        assertEquals(null to null, typeAndLabel())
        verify(exactly = 0) { result.getObject(1) }
    }

    /**
     * A primitive getter supplies the same default for an actual zero and
     * SQL NULL. Each occurrence must consult wasNull before another getter,
     * retaining signed floating zero and a real false value.
     */
    @Test
    fun physicalReadersDistinguishPrimitiveDefaultsFromSqlNull() {
        val result = mockk<ResultSet>()
        every { result.getLong(1) } returns 0L
        every { result.getFloat(2) } returns -0.0f
        every { result.getDouble(3) } returns -0.0
        every { result.getBoolean(4) } returns false
        every { result.wasNull() } returnsMany listOf(false, false, false, false, true, true, true, true)
        fun readValues() = listOf(
            JdbcPhysicalGetter.LONG.read(result, 1),
            JdbcPhysicalGetter.FLOAT.read(result, 2),
            JdbcPhysicalGetter.DOUBLE.read(result, 3),
            JdbcPhysicalGetter.BOOLEAN.read(result, 4)
        )
        assertEquals(listOf<Any?>(0L, -0.0f, -0.0, false), readValues())
        assertEquals(listOf<Any?>(null, null, null, null), readValues())
        verifyOrder {
            result.getLong(1)
            result.wasNull()
            result.getFloat(2)
            result.wasNull()
            result.getDouble(3)
            result.wasNull()
            result.getBoolean(4)
            result.wasNull()
        }
        verify(exactly = 8) { result.wasNull() }
    }

    /**
     * A mapper may produce null even for a non-null SQL cell. Keep all output
     * positions and count physical rows independently of the callback result.
     */
    @Test
    fun callbackListPreservesNullInputsAndNullOutputs() {
        val (result, driver) = cursor()
        every { driver.getColumnTypeName(1) } returns "VARCHAR"
        every { result.getString(1) } returnsMany listOf(null, "skip", "keep")
        val context = context()
        val task = KronosAtomicQueryTask("SELECT n", targetType = typeOf<String?>())
        val values = KronosResultMappers.toList(result, task, context) { row ->
            when (val text = row.get<String?>(1)) {
                null -> "absent"
                "skip" -> null
                else -> text
            }
        }
        assertEquals(listOf("absent", null, "keep"), values)
        assertEquals(3, context.returnedRows)
        verify(exactly = 3) { result.getString(1) }
    }

    /** A null first scalar must not control subsequent physical reader selection. */
    @Test
    fun scalarNullBeforeARealDefaultAndAnotherNull() {
        val (result, driver) = cursor()
        val context = context(DBType.Postgres, "PostgreSQL JDBC Driver")
        every { result.getObject(1) } returns null
        every { driver.getColumnType(1) } returns Types.BOOLEAN
        every { result.getBoolean(1) } returns false
        every { result.wasNull() } returnsMany listOf(false, true)
        val values = KronosResultMappers.toObjectList(result, typeOf<Boolean?>(), context)
        assertEquals(listOf<Any?>(null, false, null), values)
        assertEquals(3, context.returnedRows)
        verify(exactly = 1) { result.getObject(1) }
        verify(exactly = 2) { result.getBoolean(1) }
    }

    /** The SQL type is int4 even when the logical destination is a nullable Long. */
    @Test
    fun postgresBindsOnceForScalarAndPreservesZeroAndNull() {
        val context = context(DBType.Postgres, "PostgreSQL JDBC Driver")
        val (result, driver) = cursor()
        every { driver.getColumnType(1) } returns Types.INTEGER
        every { result.getObject(1) } returns 7
        every { result.getInt(1) } returns 0
        every { result.wasNull() } returnsMany listOf(false, true)

        val values = KronosResultMappers.toObjectList(result, typeOf<Long?>(), context)
        assertEquals(listOf<Any?>(7L, 0L, null), values)
        assertEquals(3, context.returnedRows)
        verify(exactly = 1) { result.metaData }
        verify(exactly = 1) { driver.getColumnType(1) }
        verify(exactly = 1) { result.getObject(1) }
        verify(exactly = 2) { result.wasNull() }
    }

    /** The requested limit must stop both physical reads and calls to next. */
    @Test
    fun firstRowAvoidsTypeLookupAndAdditionalCursorAdvances() {
        val (result, driver) = cursor()
        every { result.getObject(1) } returns "first"
        val rows = KronosResultMappers.toObjectList(result, typeOf<String>(), context(), maxRows = 1)
        assertEquals(listOf<Any?>("first"), rows)
        verify(exactly = 0) { driver.getColumnTypeName(1) }
        verify(exactly = 1) { result.next() }
    }

    /** Later rows still go through non-null validation, even after an exact-class match. */
    @Test
    fun mysqlStringChecksNullabilityOnEveryRow() {
        val (result, driver) = cursor()
        every { driver.getColumnTypeName(1) } returns "VARCHAR"
        every { result.getObject(1) } returns "first"
        every { result.getString(1) } returnsMany listOf("second", null)
        assertFailsWith<ValueMappingException> {
            KronosResultMappers.toObjectList(result, typeOf<String>(), context())
        }
        verify(exactly = 1) { driver.getColumnTypeName(1) }
        verify(exactly = 2) { result.getString(1) }
    }

    /** Connector/J exposes unsigned INT as Long and unsigned BIGINT as BigInteger. */
    @Test
    fun mysqlUnsignedTypesKeepDriverRepresentations() {
        val (result, driver) = cursor()
        every { driver.getColumnTypeName(1) } returns "INT UNSIGNED"
        every { result.getObject(1) } returns 1L
        every { result.getLong(1) } returns 4_294_967_295L
        val rows = KronosResultMappers.toObjectList(result, typeOf<Long>(), context(), maxRows = 2)
        assertEquals(listOf<Any?>(1L, 4_294_967_295L), rows)
        verify(exactly = 2) { result.next() }

        // Mixed binary, CLOB and temporal representations cannot be inferred from a JDBC type code.
        for (type in listOf("BIGINT UNSIGNED", "BIT", "TEXT", "JSON", "YEAR", "DATETIME")) {
            every { driver.getColumnTypeName(1) } returns type
            assertEquals(JdbcPhysicalGetter.OBJECT, driver.physicalGetter(context(), 1))
        }
    }

    /** Untouched decimal objects retain scale and nullability through the physical getter. */
    @Test
    fun mysqlDecimalKeepsConnectorRepresentation() {
        for (type in listOf("DECIMAL", "DECIMAL UNSIGNED")) {
            val (result, driver) = cursor()
            val amount = BigDecimal("1.2300")
            every { driver.getColumnTypeName(1) } returns type
            every { result.getObject(1) } returnsMany listOf(amount, null)
            val context = context()
            val getter = requireNotNull(driver.physicalGetter(context, 1))
            val readers = context.config.columnMappers
            assertSame(amount, readers.readPhysicalValue(result, 1, context, getter))
            assertEquals(null, readers.readPhysicalValue(result, 1, context, getter))
            verify(exactly = 2) { result.getObject(1) }
        }
    }

    /** A binary scalar preserves SQL NULL and never probes a row past the requested limit. */
    @Test
    fun postgresBinaryScalarStopsAtTheBoundedNull() {
        val (result, driver) = cursor()
        val context = context(DBType.Postgres, "PostgreSQL JDBC Driver")
        val bytes = byteArrayOf(1, 2, 3)
        every { driver.getColumnType(1) } returns Types.VARBINARY
        every { result.getObject(1) } returns bytes
        every { result.getBytes(1) } returns null
        val rows = KronosResultMappers.toObjectList(result, typeOf<ByteArray?>(), context, maxRows = 2)
        assertEquals(listOf<Any?>(bytes, null), rows)
        assertEquals(2, context.returnedRows)
        verify(exactly = 2) { result.next() }
        verify(exactly = 1) { result.getBytes(1) }
        verify(exactly = 1) { driver.getColumnType(1) }
    }

    /** Observe a vendor registration on this value and a physical override on the next row. */
    @Test
    fun mysqlBinaryScalarObservesBothReaderRegistrations() {
        val (result, driver) = cursor()
        val context = context()
        val readers = context.config.columnMappers
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        val normalized = byteArrayOf(3)
        every { driver.getColumnTypeName(1) } returns "BINARY"
        every { result.getObject(1) } returns first
        every { result.getBytes(1) } answers {
            readers.registerVendorReader({ _, _, value, _ -> if (value === second) normalized else null })
            readers.register(KronosPhysicalValueReader { _, _, _ -> KronosPhysicalReadResult.Handled(null) })
            second
        }
        val task = KronosAtomicQueryTask("SELECT payload", targetType = typeOf<ByteArray?>())
        val rows = KronosResultMappers.toList(result, task, context)
        assertEquals(listOf<Any?>(first, normalized, null), rows)
        assertEquals(3, context.returnedRows)
        verify(exactly = 1) { result.getObject(1) }
        verify(exactly = 1) { result.getBytes(1) }
    }

    /** Resolve a registration made during getString on this row and dispatch normally on the next. */
    @Test
    fun mysqlDynamicVendorReaderCanReplaceAnAlreadyBoundString() {
        val (result, driver) = cursor()
        val context = context()
        every { driver.getColumnTypeName(1) } returns "VARCHAR"
        every { result.getObject(1) } returnsMany listOf("a", "c")
        every { result.getString(1) } answers {
            context.config.columnMappers.registerVendorReader({ _, _, value, _ -> value.toString().uppercase() })
            "b"
        }
        val rows = KronosResultMappers.toObjectList(result, typeOf<String>(), context)
        assertEquals(listOf<Any?>("a", "B", "C"), rows)
        verify(exactly = 1) { result.getString(1) }
        verify(exactly = 2) { result.getObject(1) }
    }

    /**
     * A custom physical reader installed during a getter may fetch its own
     * metadata. Reusing the mapper's metadata must not bypass that callback.
     */
    @Test
    fun scalarBindingDoesNotInterceptReaderMetadataAccess() {
        val (result, driver) = cursor()
        val context = context()
        every { driver.getColumnTypeName(1) } returns "VARCHAR"
        every { result.getObject(1) } returns "first"
        every { result.getString(1) } answers {
            // This registration takes effect on the next physical read.
            context.config.columnMappers.register(KronosPhysicalValueReader { cursor, position, _ ->
                KronosPhysicalReadResult.Handled(cursor.metaData.getColumnLabel(position))
            })
            "second"
        }

        val rows = KronosResultMappers.toObjectList(result, typeOf<String>(), context)
        assertEquals(listOf<Any?>("first", "second", "n"), rows)
        verify(exactly = 1) { result.getObject(1) }
        verify(exactly = 1) { result.getString(1) }
        verify(exactly = 2) { result.metaData }
        verify(exactly = 2) { driver.getColumnLabel(1) }
    }

    /** No column type metadata is required when a registered physical reader handles SQL NULL. */
    @Test
    fun customReaderCanSuppressAllDriverReads() {
        val (result, driver) = cursor()
        val context = context()
        context.config.columnMappers.register(KronosPhysicalValueReader { _, _, _ ->
            KronosPhysicalReadResult.Handled(null)
        })
        val rows = KronosResultMappers.toObjectList(result, typeOf<Int?>(), context)
        assertEquals(listOf<Any?>(null, null, null), rows)
        verify(exactly = 0) { driver.getColumnTypeName(1) }
        verify(exactly = 0) { result.getObject(1) }
    }

    /** A missing metadata feature allows ordinary dispatch. Never retry a failed cell read. */
    @Test
    fun onlyUnsupportedMetadataFallsBackToGetObject() {
        val (result, driver) = cursor()
        every { driver.getColumnTypeName(1) } throws SQLFeatureNotSupportedException()
        every { result.getObject(1) } returnsMany listOf(1, 2, 3)
        assertEquals(listOf<Any?>(1, 2, 3), KronosResultMappers.toObjectList(result, typeOf<Int>(), context()))

        val (broken, metadata) = cursor()
        val failure = SQLFeatureNotSupportedException("getter failed")
        every { metadata.getColumnTypeName(1) } returns "INT"
        every { broken.getObject(1) } returns 1
        every { broken.getInt(1) } throws failure
        assertSame(failure, assertFailsWith<SQLFeatureNotSupportedException> {
            KronosResultMappers.toObjectList(broken, typeOf<Int>(), context())
        })
        verify(exactly = 1) { broken.getObject(1) }
    }

    /** Raw maps retain getObject even if the dialect suggests a possible shortcut. */
    @Test
    fun mysqlMapRequiresBothACompleteProjectionAndConnectorJ() {
        val target = typeOf<Map<String, Any?>>()
        val column = ResultColumnMetadata(typeOf<String?>(), columnLabel = "n")
        for ((declared, driver) in listOf(true to "MySQL Connector/J", false to "MySQL Connector/J", true to "MariaDB")) {
            val (result, metadata) = cursor()
            val typed = declared && driver == "MySQL Connector/J"
            every { metadata.getColumnTypeName(1) } returns "VARCHAR"
            every { result.getObject(1) } returns "a"
            every { result.getString(1) } returnsMany listOf("a", null)
            val task = KronosAtomicQueryTask(
                sql = "SELECT n", targetType = target,
                resultColumns = if (declared) mapOf("n" to column) else emptyMap()
            )
            val rows = KronosResultMappers.toList(result, task, context(driver = driver))
            assertNotSame(rows[0], rows[1])
            assertEquals(if (typed) null else "a", (rows[2] as Map<*, *>)["n"])
            verify(exactly = 1) { result.metaData }
            verify(exactly = if (typed) 2 else 0) { result.getString(1) }
            verify(exactly = if (typed) 1 else 3) { result.getObject(1) }
        }
    }

    /**
     * Fold only the first and last rows. A repeated read by label and a second
     * logical target must share the original physical value, including SQL NULL.
     * The retained first view must already be invalid inside the next callback.
     */
    @Test
    fun postgresFoldSharesOnePhysicalReadAcrossTargets() {
        val (result, driver) = cursor()
        val context = context(DBType.Postgres, "PostgreSQL JDBC Driver")
        val task = KronosAtomicQueryTask("SELECT n", targetType = typeOf<Int?>())
        every { driver.getColumnType(1) } returns Types.INTEGER
        every { result.getInt(1) } returnsMany listOf(7, 0)
        every { result.wasNull() } returns true
        var previous: KronosRow? = null
        val values = KronosResultMappers.foldRows(result, task, context, mutableListOf<Int?>()) { rows, row ->
            previous?.let { expired -> assertFailsWith<IllegalStateException> { expired.get<Int?>(1) } }
            previous = row
            if (row.rowNumber != 1) {
                val value = row.get<Int?>(1)
                assertEquals(value, row.get<Int?>("n"))
                assertEquals(value?.toLong(), row.get<Long?>(1))
                rows.add(value)
            }
            rows
        }
        assertEquals(listOf<Int?>(7, null), values.toList())
        assertEquals(3, context.returnedRows)
        verify(exactly = 1) { driver.getColumnType(1) }
        verify(exactly = 2) { result.getInt(1) }
        verify(exactly = 1) { result.wasNull() }
    }

    /**
     * Register a reader after the optimized first row. A handled null consumes
     * no driver value. A later decline must resume the ordinary getObject path.
     */
    @Test
    fun mysqlCallbackRechecksPhysicalReadersAfterBinding() {
        val (result, driver) = cursor()
        val context = context()
        val task = KronosAtomicQueryTask("SELECT n", targetType = typeOf<String?>())
        every { driver.getColumnTypeName(1) } returns "VARCHAR"
        every { result.getString(1) } returns "first"
        every { result.getObject(1) } returns "last"
        var reads = 0
        val values = KronosResultMappers.toList(result, task, context) { row ->
            val value = row.get<String?>("n")
            if (row.rowNumber == 0) {
                context.config.columnMappers.register(KronosPhysicalValueReader { _, _, _ ->
                    if (reads++ == 0) KronosPhysicalReadResult.Handled(null)
                    else KronosPhysicalReadResult.NotHandled
                })
            }
            assertEquals(value, row.get<String?>(1))
            value
        }
        assertEquals(listOf("first", null, "last"), values)
        assertEquals(2, reads)
        verify(exactly = 1) { driver.getColumnTypeName(1) }
        verify(exactly = 1) { result.getString(1) }
        verify(exactly = 1) { result.getObject(1) }
    }
}
