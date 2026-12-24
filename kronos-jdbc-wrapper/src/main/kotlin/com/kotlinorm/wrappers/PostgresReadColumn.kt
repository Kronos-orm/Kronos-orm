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
    private val jdbcType: Int,
    metadata: ResultColumnMetadata
) {
    private val decoder = JdbcColumnDecoder(metadata)

    /** Always consult the live registry, even for two consecutive values of the same type. */
    fun read(result: ResultSet, context: KronosStatementContext): Any? {
        val raw = context.config.columnMappers.readPostgresValue(result, position, context, jdbcType)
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
                column.label, column.position, driver.getColumnType(column.position), requireNotNull(column.metadata)
            )
        }
    }
}

/**
 * Only physical representations identical to pgjdbc's ordinary getObject result
 * are eligible. In particular NUMERIC can be NaN, BIT can be a bit string and
 * user-defined types can have custom materializers. Those stay on the generic path.
 * SQL NULL can only produce the primitive getter's default value. Inspect wasNull
 * immediately in that case, before invoking any reader or accessing another cell.
 */
internal fun ResultSet.postgresValue(position: Int, jdbcType: Int): Any? = when (jdbcType) {
    Types.INTEGER -> getInt(position).let { if (it == 0 && wasNull()) null else it }
    Types.BIGINT -> getLong(position).let { if (it == 0L && wasNull()) null else it }
    Types.REAL -> getFloat(position).let { if (it == 0f && wasNull()) null else it }
    Types.DOUBLE -> getDouble(position).let { if (it == 0.0 && wasNull()) null else it }
    Types.BOOLEAN -> getBoolean(position).let { if (!it && wasNull()) null else it }
    Types.VARCHAR, Types.CHAR -> getString(position)
    Types.BINARY, Types.VARBINARY -> getBytes(position)
    // Keep java.sql types. Reading LocalDateTime directly would change the codec
    // input, historical date handling and the behavior of STRICT and DISABLED.
    Types.DATE -> getDate(position)
    Types.TIMESTAMP -> getTimestamp(position)
    else -> getObject(position)
}
