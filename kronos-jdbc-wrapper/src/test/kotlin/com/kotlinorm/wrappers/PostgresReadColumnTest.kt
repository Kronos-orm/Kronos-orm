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
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Types
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class PostgresReadColumnTest {
    private fun context(driver: String = "PostgreSQL JDBC Driver") = KronosStatementContext(
        originalSql = "SELECT n", jdbcSql = "SELECT n", params = emptyList(),
        parameterNames = emptyList(), operationType = KOperationType.SELECT,
        dbType = DBType.Postgres, databaseProductName = "PostgreSQL",
        config = KronosJdbcConfig(DBType.Postgres, "PostgreSQL", "jdbc:postgresql:test", driver)
    )

    /** Supply only the metadata consumed by a single projected int4. */
    private fun cursor(): ResultSet {
        val metadata = mockk<ResultSetMetaData>()
        every { metadata.columnCount } returns 1
        every { metadata.getColumnLabel(1) } returns "n"
        every { metadata.getColumnType(1) } returns Types.INTEGER
        val cursor = mockk<ResultSet>()
        every { cursor.metaData } returns metadata
        every { cursor.next() } returnsMany listOf(true, true, true, false)
        return cursor
    }

    /** Run the public map path so the first row and subsequent planned reads share a contract. */
    private fun numbers(result: ResultSet, context: KronosStatementContext, declared: Boolean = true): List<Any?> {
        val task = KronosAtomicQueryTask(
            sql = "SELECT n",
            targetType = typeOf<Map<String, Any?>>(),
            resultColumns = if (declared) mapOf("n" to ResultColumnMetadata(typeOf<Int?>(), columnLabel = "n"))
            else emptyMap()
        )
        return KronosResultMappers.toList(result, task, context).map { (it as Map<*, *>)["n"] }
    }

    @Test
    fun typedMapDistinguishesZeroAndNull() {
        val result = cursor()
        every { result.getObject(1) } returns 7
        every { result.getInt(1) } returns 0
        every { result.wasNull() } returnsMany listOf(false, true)
        assertEquals(listOf<Any?>(7, 0, null), numbers(result, context()))
        verify(exactly = 1) { result.getObject(1) }
        verify(exactly = 2) { result.wasNull() }
    }

    /** A driver's callback can install a vendor reader in the middle of a row. */
    @Test
    fun dynamicVendorReaderSeesCurrentAndFollowingCells() {
        val result = cursor()
        val context = context()
        every { result.getObject(1) } returnsMany listOf(1, 3)
        every { result.getInt(1) } answers {
            context.config.columnMappers.registerVendorReader({ _, _, value, _ -> (value as Int) + 10 })
            2
        }
        assertEquals(listOf<Any?>(1, 12, 13), numbers(result, context))
        verify(exactly = 1) { result.getInt(1) }
    }

    @Test
    fun rawMapAndOtherPostgresDriversKeepGetObject() {
        for ((declared, config) in listOf(false to context(), true to context("Other"))) {
            val result = cursor()
            every { result.getObject(1) } returnsMany listOf(1, 0, null)
            assertEquals(listOf<Any?>(1, 0, null), numbers(result, config, declared))
            verify(exactly = 0) { result.getInt(1) }
        }
    }

    /** pgjdbc exposes bool and bit strings under one JDBC code. Only bool permits getBoolean. */
    @Test
    fun postgresBooleanReportedAsBitPreservesFalseAndNull() {
        val result = cursor()
        val metadata = result.metaData
        every { metadata.getColumnType(1) } returns Types.BIT
        every { metadata.getColumnTypeName(1) } returns "bool"
        every { result.getBoolean(1) } returns false
        every { result.wasNull() } returnsMany listOf(false, true)
        val getter = metadata.postgresGetter(1)
        assertEquals(false, getter.read(result, 1))
        assertEquals(null, getter.read(result, 1))
        verify(exactly = 0) { result.getObject(1) }
    }

    /** Preserve physical representation for special values and never retry a failed getter. */
    @Test
    fun exceptionalValuesKeepDriverSemantics() {
        val result = cursor()
        every { result.getObject(1) } returnsMany listOf(Double.NaN, "1010")
        val metadata = result.metaData
        every { metadata.getColumnType(1) } returnsMany listOf(Types.NUMERIC, Types.BIT, Types.DOUBLE, Types.INTEGER)
        every { metadata.getColumnTypeName(1) } returns "bit"
        assertEquals(Double.NaN, metadata.postgresGetter(1).read(result, 1))
        assertEquals("1010", metadata.postgresGetter(1).read(result, 1))
        every { result.getDouble(1) } returns -0.0
        every { result.wasNull() } returns false
        assertEquals(-0.0, metadata.postgresGetter(1).read(result, 1))
        val error = SQLException("broken integer")
        every { result.getInt(1) } throws error
        assertSame(error, assertFailsWith<SQLException> { metadata.postgresGetter(1).read(result, 1) })
        verify(exactly = 2) { result.getObject(1) }
    }
}
