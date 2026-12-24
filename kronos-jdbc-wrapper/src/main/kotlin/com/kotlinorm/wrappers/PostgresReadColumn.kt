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
internal class PostgresReadColumn(
    val label: String,
    private val position: Int,
    private val getter: PostgresGetter,
    metadata: ResultColumnMetadata
) {
    private val decoder = JdbcColumnDecoder(metadata)

    /** Always consult the live registry, even for two consecutive values of the same type. */
    fun read(result: ResultSet, context: KronosStatementContext): Any? {
        val raw = context.config.columnMappers.readPostgresValue(result, position, context, getter)
        return decoder.decode(raw, context.dbType)
    }
}

/**
 * A PostgreSQL dialect can be used with other drivers. Only pgjdbc provides the
 * getObject representations assumed below. A driver without metadata support
 * simply keeps the original untyped path, without probing any column values.
 */
internal fun <T> ResultSet.withPostgresMetadata(
    context: KronosStatementContext,
    bind: (ResultSetMetaData) -> T
): T? {
    if (context.dbType != DBType.Postgres || context.config.driverName != "PostgreSQL JDBC Driver") return null
    return try {
        bind(metaData)
    } catch (_: SQLFeatureNotSupportedException) {
        null
    }
}

/**
 * Keep a raw map raw, including mixed projections with missing descriptors.
 * A complete typed projection can use the same physical readers as entities.
 */
internal fun Array<JdbcReadColumn>.postgresMapColumns(
    result: ResultSet,
    context: KronosStatementContext
): Array<PostgresReadColumn>? {
    if (context.dbType != DBType.Postgres || any { it.metadata == null }) return null
    return result.withPostgresMetadata(context) { driver ->
        Array(size) { index ->
            val column = this[index]
            PostgresReadColumn(
                column.label, column.position, driver.postgresGetter(column.position), requireNotNull(column.metadata)
            )
        }
    }
}

/**
 * Resolve JDBC type codes once per physical column. pgjdbc can expose PostgreSQL
 * bool as BIT. A real bit string must retain the driver's getObject behavior.
 * NUMERIC also stays generic because it can contain non-decimal special values.
 */
internal fun ResultSetMetaData.postgresGetter(position: Int): PostgresGetter = when (getColumnType(position)) {
    Types.INTEGER -> PostgresGetter.INT
    Types.BIGINT -> PostgresGetter.LONG
    Types.REAL -> PostgresGetter.FLOAT
    Types.DOUBLE -> PostgresGetter.DOUBLE
    Types.BOOLEAN -> PostgresGetter.BOOLEAN
    Types.BIT -> if (getColumnTypeName(position) == "bool") PostgresGetter.BOOLEAN else PostgresGetter.OBJECT
    Types.VARCHAR, Types.CHAR -> PostgresGetter.STRING
    Types.BINARY, Types.VARBINARY -> PostgresGetter.BYTES
    Types.DATE -> PostgresGetter.DATE
    Types.TIMESTAMP -> PostgresGetter.TIMESTAMP
    Types.NUMERIC, Types.DECIMAL -> PostgresGetter.NUMERIC
    else -> PostgresGetter.OBJECT
}

/**
 * Primitive wrappers, strings and byte arrays have final runtime classes.
 * Other getters only recognize an exact ordinary class. Temporal subclasses,
 * special numbers and arbitrary objects still require vendor classification.
 */
internal enum class PostgresGetter(val plainClass: Class<*>? = null) {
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
    fun read(result: ResultSet, position: Int): Any? = with(result) {
        when (this@PostgresGetter) {
            INT -> getInt(position).let { if (it == 0 && wasNull()) null else it }
            LONG -> getLong(position).let { if (it == 0L && wasNull()) null else it }
            FLOAT -> getFloat(position).let { if (it == 0f && wasNull()) null else it }
            DOUBLE -> getDouble(position).let { if (it == 0.0 && wasNull()) null else it }
            BOOLEAN -> getBoolean(position).let { if (!it && wasNull()) null else it }
            STRING -> getString(position)
            BYTES -> getBytes(position)
            DATE -> getDate(position)
            TIMESTAMP -> getTimestamp(position)
            NUMERIC, OBJECT -> getObject(position)
        }
    }
}
