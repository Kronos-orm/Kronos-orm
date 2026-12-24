/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.wrappers

import com.kotlinorm.enums.DBType
import java.sql.Connection
import java.sql.ResultSet

/**
 * Mutable JDBC behavior configured on a wrapper and snapshotted for each statement handle.
 *
 * Argument factories operate only at physical binding time, and column mappers operate only
 * at physical result-reading time. Neither registry performs logical target conversion.
 *
 * @param dbType Kronos database dialect associated with this configuration
 * @param databaseProductName product name reported by JDBC metadata
 * @param url JDBC URL used for diagnostics and plugin matching
 * @param driverName JDBC driver name used for diagnostics and plugin matching
 * @param arguments ordered physical parameter binders
 * @param columnMappers ordered physical result readers and vendor normalizers
 * @param source settings to copy once for a new handle, or null for a fresh wrapper
 */
class KronosJdbcConfig private constructor(
    val dbType: DBType,
    val databaseProductName: String,
    val url: String,
    val driverName: String,
    val arguments: KronosArgumentRegistry,
    val columnMappers: KronosColumnMapperRegistry,
    source: KronosJdbcConfig?
) {
    /** Create a wrapper configuration with fresh settings and the requested registries. */
    constructor(
        dbType: DBType,
        databaseProductName: String,
        url: String,
        driverName: String,
        arguments: KronosArgumentRegistry = KronosArgumentRegistry.defaults(),
        columnMappers: KronosColumnMapperRegistry = KronosColumnMapperRegistry.defaults()
    ) : this(dbType, databaseProductName, url, driverName, arguments, columnMappers, null)

    /** Pools may override eviction when JDBC rollback fails. Snapshot the callback with the other settings. */
    var discardConnection: (Connection) -> Unit = source?.discardConnection ?: { it.abort { command -> command.run() } }

    /** Converts driver SQLExceptions after the operation has failed. */
    var exceptionTranslator: KronosSQLExceptionTranslator = source?.exceptionTranslator ?: SqlStateSQLExceptionTranslator()

    /** Controls whether collected JDBC warnings are ignored or raised. */
    var warningPolicy: KronosSqlWarningPolicy = source?.warningPolicy ?: KronosSqlWarningPolicy.IGNORE

    /** Statement-level fetch, row-limit, timeout, and lifecycle settings. */
    var statement: KronosStatementSettings = source?.statement?.copy() ?: KronosStatementSettings()

    /** Result-set type, concurrency, and holdability requested at prepare time. */
    var resultSet: KronosResultSetSettings = source?.resultSet?.copy() ?: KronosResultSetSettings()

    /** Optional Oracle `LONG`/`LONG RAW` read-order workaround. */
    var oracleLongColumnStrategy: KronosOracleLongColumnStrategy =
        source?.oracleLongColumnStrategy ?: KronosOracleLongColumnStrategy.DISABLED

    /** Names of automatically applied database plugins, in installation order. */
    val loadedPlugins: MutableList<String> = if (source == null) mutableListOf() else ArrayList(source.loadedPlugins)

    /**
     * Captures current settings and registry order for one statement handle.
     *
     * Mutable settings and plugin names belong to this handle. Registry copies isolate
     * subsequent registrations even when a nested write starts while a batch is binding.
     * The constructor initializes each setting directly from the source without keeping
     * a parent reference or creating throwaway defaults. The translator is reused.
     *
     * @return independently mutable configuration with equivalent current values
     */
    fun snapshot(): KronosJdbcConfig =
        KronosJdbcConfig(
            dbType = dbType,
            databaseProductName = databaseProductName,
            url = url,
            driverName = driverName,
            arguments = arguments.copy(),
            columnMappers = columnMappers.copy(),
            source = this
        )
}

/** Settings applied to every prepared statement created from a configuration snapshot. */
data class KronosStatementSettings(
    var fetchSize: Int? = null,
    var maxRows: Int? = null,
    var queryTimeoutSeconds: Int? = null,
    var poolable: Boolean? = null,
    var escapeProcessing: Boolean? = null,
    var closeOnCompletion: Boolean = false
)

/** JDBC result-set characteristics requested when preparing non-generated-key statements. */
data class KronosResultSetSettings(
    var type: Int = ResultSet.TYPE_FORWARD_ONLY,
    var concurrency: Int = ResultSet.CONCUR_READ_ONLY,
    var holdability: Int? = null
)

/** Determines whether collected JDBC warnings are retained only or raised as exceptions. */
enum class KronosSqlWarningPolicy {
    IGNORE,
    THROW
}

/** Selects handling for Oracle's order-sensitive `LONG` and `LONG RAW` columns. */
enum class KronosOracleLongColumnStrategy {
    DISABLED,

    /**
     * Read Oracle LONG/LONG RAW columns before all other columns in the same row.
     *
     * This is a vendor workaround, not a generic JDBC behavior from Spring/Jdbi.
     */
    READ_FIRST
}
