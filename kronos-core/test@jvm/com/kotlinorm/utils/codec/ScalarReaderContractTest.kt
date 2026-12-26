/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.utils.codec

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import java.sql.Date
import java.sql.Time
import java.sql.Timestamp
import java.time.DateTimeException
import java.time.LocalDateTime
import kotlin.jvm.javaObjectType
import kotlin.reflect.KClassifier
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class ScalarReaderContractTest {
    /** Sharing a declaration across an assignment and a result must not widen the parameter. */
    @Test
    fun integerReadersKeepDirectionAndTypeKeyIndependent() {
        val info = StaticTypeInfo(StaticTypeRef("kotlin.Int", false))
        val target = typeOf<Int>()
        val input = databaseScalarReader(target, null, info, false)
        val result = databaseScalarReader(target, null, info, true)
        assertNull(input.read(3L))
        assertEquals(3, result.read(3L))
        assertNull(result.read(Int.MAX_VALUE.toLong() + 1))
        assertSame<Class<*>?>(Int::class.javaObjectType, result.jdbcIdentityClass())

        // A projection with another target cannot reuse or replace the original pair.
        val mismatch = databaseScalarReader(typeOf<Long>(), null, info, true)
        assertNull(mismatch.read(3))
        assertEquals(3L, mismatch.read(3L))
        assertSame(result, databaseScalarReader(target, null, info, true))
        assertSame(input, databaseScalarReader(target, null, info, false))
        assertEquals(3L, databaseScalarReader(typeOf<Long>(), null, null, true).read(3))
    }

    /** An already populated descriptor does not prove safety for arbitrary reflected declarations. */
    @Test
    fun unstableFieldsAndTypesNeverInheritDirectReaders() {
        val info = StaticTypeInfo(StaticTypeRef("kotlin.Int", false))
        val target = typeOf<Int>()
        val dynamic = object : Field("id", "id", kType = target) {}
        val forwarding = object : KType by target {
            override val classifier: KClassifier? get() = error("Unstable classifier was inspected")
        }
        assertEquals(1, databaseScalarReader(target, null, info, true).read(1L))
        assertSame(DatabaseScalarReader.NONE, databaseScalarReader(target, dynamic, info, true))
        assertSame(DatabaseScalarReader.NONE, databaseScalarReader(forwarding, null, info, true))
        assertSame(DatabaseScalarReader.NONE, databaseScalarReader(target, null, info.copy(enumKey = "Status"), true))
        assertSame(DatabaseScalarReader.NONE, databaseScalarReader(typeOf<List<Int>>(), null, null, true))
        assertSame(DatabaseScalarReader.NONE, databaseScalarReader(typeOf<Any>(), null, null, true))
        assertNull(dynamic.directDatabaseParameter(1, null))
    }

    /** Integer-backed Boolean results accept driver widths without parsing text or rounding decimals. */
    @Test
    fun booleanReadSeparatesIdentityFromConversion() {
        val reader = assertIs<DatabaseScalarConversion>(databaseScalarReader(typeOf<Boolean>(), null, null, true))
        assertSame<Class<*>?>(Boolean::class.javaObjectType, reader.jdbcIdentityClass())
        assertEquals(true, reader.read(true))
        assertNull(reader.read(1))
        assertEquals(true, reader.normalize((-1).toByte(), null))
        assertEquals(false, reader.normalize(0.toShort(), null))
        assertEquals(true, reader.normalize(Long.MIN_VALUE, null))
        assertEquals(false, reader.normalize(0, null))
        assertNull(reader.normalize("true", null))
        assertNull(reader.normalize(0.5, null))
    }

    /** Only the dialect's requested physical type can authorize Boolean and timestamp conversion. */
    @Test
    fun directParametersFollowPhysicalTypeAndStorage() {
        val flag = Field("flag", "flag", kType = typeOf<Boolean?>())
        assertEquals(true, flag.directDatabaseParameter(true, typeOf<Boolean>()))
        assertEquals(1, flag.directDatabaseParameter(true, typeOf<Int>()))
        assertEquals(0, flag.directDatabaseParameter(false, typeOf<Int>()))
        assertNull(flag.directDatabaseParameter(true, typeOf<String>()))
        assertNull(flag.directDatabaseParameter(1, typeOf<Int>()))
        assertNull(Field("raw", "raw", kType = typeOf<Int>(), serializable = true).directDatabaseParameter(1, null))
        val stamp = LocalDateTime.parse("2025-01-17T12:34:56.123456789")
        val created = Field("created", "created", kType = typeOf<LocalDateTime>())
        assertSame(stamp, created.directDatabaseParameter(stamp, null))
        assertEquals(Timestamp.valueOf(stamp), created.directDatabaseParameter(stamp, typeOf<Timestamp>()))
        assertNull(created.directDatabaseParameter(stamp, typeOf<Timestamp?>()))
    }

    /** Unsupported driver pairs must reach the registry before timezone validation or vendor callbacks. */
    @Test
    fun temporalReaderValidatesZoneOnlyForAnExactJdbcPair() {
        val vendor = object : Timestamp(0L) {
            override fun toLocalDateTime(): LocalDateTime = error("Vendor conversion called during matching")
        }
        val invalid = "Invalid/Kronos"
        val clock = Time.valueOf("13:37:41")
        assertNull(JdbcLocalReader.TIMESTAMP.jdbcIdentityClass())
        assertNull(JdbcLocalReader.TIMESTAMP.normalize(vendor, invalid))
        assertNull(JdbcLocalReader.DATE.normalize(clock, invalid))
        assertNull(JdbcLocalReader.TIME.normalize(Date(0L), invalid))
        assertFailsWith<DateTimeException> { JdbcLocalReader.TIME.normalize(clock, invalid) }
        assertEquals(clock.toLocalTime(), JdbcLocalReader.TIME.normalize(clock, "UTC"))
    }
}
