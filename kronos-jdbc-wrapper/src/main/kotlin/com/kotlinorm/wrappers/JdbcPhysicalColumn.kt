/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.enums.DBType
import com.kotlinorm.utils.JdbcColumnDecoder
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLFeatureNotSupportedException
import java.sql.Types

/**
 * Use the driver's physical SQL type independently of the Kotlin assignment target.
 * For example, an int4 mapped to Long still delivers an Integer to the active codec.
 * Keep these bindings local to a single multi-row result set.
 */
internal class JdbcPhysicalColumn(
    val label: String,
    private val position: Int,
    private val getter: JdbcPhysicalGetter,
    metadata: ResultColumnMetadata
) {
    private val decoder = JdbcColumnDecoder(metadata)

    /** Always consult the live registry, even for two consecutive values of the same type. */
    fun read(result: ResultSet, context: KronosStatementContext): Any? {
        val raw = context.config.columnMappers.readPhysicalValue(result, position, context, getter)
        return decoder.decode(raw, context.dbType)
    }
}

/**
 * A dialect alone does not identify a driver. Bind only against the physical
 * representations of pgjdbc and Connector/J. Metadata is optional here, but
 * a failure while reading a cell must never be caught and retried.
 */
internal inline fun <T> KronosStatementContext.withPhysicalMetadata(bind: (DBType) -> T): T? {
    val supported = when (dbType) {
        DBType.Postgres -> config.driverName == "PostgreSQL JDBC Driver"
        DBType.Mysql -> config.driverName == "MySQL Connector/J"
        else -> false
    }
    if (!supported || !config.columnMappers.canBindPhysicalGetter()) return null
    return try {
        bind(dbType)
    } catch (_: SQLFeatureNotSupportedException) {
        null
    }
}

/** A scalar or constructor projection can reuse the metadata that resolved its label. */
internal fun ResultSetMetaData.physicalGetter(context: KronosStatementContext, position: Int): JdbcPhysicalGetter? =
    context.withPhysicalMetadata { db -> physicalGetter(db, position) }

/** Only called after checking the driver name in [withPhysicalMetadata]. */
internal fun ResultSetMetaData.physicalGetter(dbType: DBType, position: Int): JdbcPhysicalGetter =
    if (dbType == DBType.Postgres) postgresGetter(position) else mysqlGetter(position)

/**
 * Keep a raw map raw, including mixed projections with missing descriptors.
 * A complete typed projection can use the same physical readers as entities.
 */
internal fun Array<JdbcReadColumn>.physicalMapColumns(
    driver: ResultSetMetaData,
    context: KronosStatementContext
): Array<JdbcPhysicalColumn>? {
    if (any { it.metadata == null }) return null
    return context.withPhysicalMetadata { db ->
        Array(size) { index ->
            val column = this[index]
            val getter = driver.physicalGetter(db, column.position)
            JdbcPhysicalColumn(column.label, column.position, getter, requireNotNull(column.metadata))
        }
    }
}

/**
 * Connector/J reports unsigned widths in getColumnTypeName, unlike the JDBC
 * integer type code. Match the getters used by its getObject implementation.
 * BIGINT UNSIGNED is a BigInteger, BIT can be binary, and TEXT can use a CLOB
 * encoding override. Leave these and driver-configurable types to getObject.
 */
private fun ResultSetMetaData.mysqlGetter(position: Int): JdbcPhysicalGetter = when (getColumnTypeName(position)) {
    "INT", "SMALLINT", "SMALLINT UNSIGNED", "MEDIUMINT", "MEDIUMINT UNSIGNED" -> JdbcPhysicalGetter.INT
    "INT UNSIGNED", "BIGINT" -> JdbcPhysicalGetter.LONG
    "FLOAT", "FLOAT UNSIGNED" -> JdbcPhysicalGetter.FLOAT
    "DOUBLE", "DOUBLE UNSIGNED" -> JdbcPhysicalGetter.DOUBLE
    "VARCHAR", "CHAR", "ENUM", "SET", "TINYTEXT" -> JdbcPhysicalGetter.STRING
    "BINARY", "VARBINARY" -> JdbcPhysicalGetter.BYTES
    // Keep Connector/J's own decimal parsing and scale. An exact BigDecimal
    // result does not need to run the full ordinary JDBC class classifier.
    "DECIMAL", "DECIMAL UNSIGNED" -> JdbcPhysicalGetter.NUMERIC
    else -> JdbcPhysicalGetter.OBJECT
}

/**
 * Resolve JDBC type codes once per physical column. pgjdbc can expose PostgreSQL
 * bool as BIT. A real bit string must retain the driver's getObject behavior.
 * NUMERIC also stays generic because it can contain non-decimal special values.
 */
internal fun ResultSetMetaData.postgresGetter(position: Int): JdbcPhysicalGetter = when (val type = getColumnType(position)) {
    Types.INTEGER -> JdbcPhysicalGetter.INT
    Types.BIGINT -> JdbcPhysicalGetter.LONG
    Types.REAL -> JdbcPhysicalGetter.FLOAT
    Types.DOUBLE -> JdbcPhysicalGetter.DOUBLE
    Types.BOOLEAN -> JdbcPhysicalGetter.BOOLEAN
    Types.BIT -> if (getColumnTypeName(position) == "bool") JdbcPhysicalGetter.BOOLEAN else JdbcPhysicalGetter.OBJECT
    else -> postgresReferenceGetter(type)
}

/** Reference getters return SQL NULL directly. No second JDBC metadata read is needed. */
private fun postgresReferenceGetter(type: Int): JdbcPhysicalGetter = when (type) {
    Types.VARCHAR, Types.CHAR -> JdbcPhysicalGetter.STRING
    Types.BINARY, Types.VARBINARY -> JdbcPhysicalGetter.BYTES
    Types.DATE -> JdbcPhysicalGetter.DATE
    Types.TIMESTAMP -> JdbcPhysicalGetter.TIMESTAMP
    Types.NUMERIC, Types.DECIMAL -> JdbcPhysicalGetter.NUMERIC
    else -> JdbcPhysicalGetter.OBJECT
}

/**
 * Primitive wrappers, strings and byte arrays have final runtime classes.
 * Other getters only recognize an exact ordinary class. Temporal subclasses,
 * special numbers and arbitrary objects still require vendor classification.
 */
internal enum class JdbcPhysicalGetter(val plainClass: Class<*>? = null) {
    INT, LONG, FLOAT, DOUBLE, BOOLEAN, STRING, BYTES,
    DATE(java.sql.Date::class.java),
    TIMESTAMP(java.sql.Timestamp::class.java),
    NUMERIC(java.math.BigDecimal::class.java),
    OBJECT(Any::class.java);

    /**
     * Read exactly one cell. Inspect wasNull immediately when a primitive getter
     * returns its default. Preserve JDBC temporal objects as the input to custom
     * codecs, strict mode and the calendar-aware built-in conversion.
     */
    fun read(result: ResultSet, position: Int): Any? = when (this) {
        STRING -> result.getString(position)
        INT -> result.nullableInt(position)
        LONG -> result.nullableLong(position)
        FLOAT -> result.nullableFloat(position)
        DOUBLE -> result.nullableDouble(position)
        BOOLEAN -> result.nullableBoolean(position)
        BYTES, DATE, TIMESTAMP, NUMERIC, OBJECT -> readReference(result, position)
    }

    private fun readReference(result: ResultSet, position: Int): Any? = when (this) {
        BYTES -> result.getBytes(position)
        DATE -> result.getDate(position)
        TIMESTAMP -> result.getTimestamp(position)
        else -> result.getObject(position)
    }

    private fun ResultSet.nullableInt(position: Int): Int? {
        val value = getInt(position)
        return if (value == 0 && wasNull()) null else value
    }

    private fun ResultSet.nullableLong(position: Int): Long? {
        val value = getLong(position)
        return if (value == 0L && wasNull()) null else value
    }

    private fun ResultSet.nullableFloat(position: Int): Float? {
        val value = getFloat(position)
        return if (value == 0f && wasNull()) null else value
    }

    private fun ResultSet.nullableDouble(position: Int): Double? {
        val value = getDouble(position)
        return if (value == 0.0 && wasNull()) null else value
    }

    private fun ResultSet.nullableBoolean(position: Int): Boolean? {
        val value = getBoolean(position)
        return if (!value && wasNull()) null else value
    }
}
