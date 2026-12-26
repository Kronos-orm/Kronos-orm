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
 * Mutable JDBC behavior configured on a wrapper and snapshotted for each operation.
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
 * @param source settings to copy once for a new operation, or null for a fresh wrapper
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
    @Volatile
    var discardConnection: (Connection) -> Unit = source?.discardConnection ?: { it.abort { command -> command.run() } }

    /** Converts driver SQLExceptions after the operation has failed. */
    @Volatile
    var exceptionTranslator: KronosSQLExceptionTranslator = source?.exceptionTranslator ?: SqlStateSQLExceptionTranslator()

    /** Controls whether collected JDBC warnings are ignored or raised. */
    @Volatile
    var warningPolicy: KronosSqlWarningPolicy = source?.warningPolicy ?: KronosSqlWarningPolicy.IGNORE

    /** Statement-level fetch, row-limit, timeout, and lifecycle settings. */
    @Volatile
    var statement: KronosStatementSettings = source?.statement?.copy() ?: KronosStatementSettings()

    // A null slot means the standard forward-only, read-only cursor. Never
    // expose a shared settings object: clients can mutate a retained reference.
    @Volatile
    internal var configuredResultSet: KronosResultSetSettings? = source?.configuredResultSet?.copy()
        private set

    /** Materialize an operation-local mutable configuration only on public access. */
    var resultSet: KronosResultSetSettings
        get() = configuredResultSet ?: synchronized(this) {
            configuredResultSet ?: KronosResultSetSettings().also { configuredResultSet = it }
        }
        set(value) = synchronized(this) { configuredResultSet = value }

    /** Optional Oracle `LONG`/`LONG RAW` read-order workaround. */
    @Volatile
    var oracleLongColumnStrategy: KronosOracleLongColumnStrategy =
        source?.oracleLongColumnStrategy ?: KronosOracleLongColumnStrategy.DISABLED

    // Automatic configuration normally installs one plugin. Capture that
    // immutable name now, without allocating a list and its array per query.
    // Preserve a full defensive copy for applications installing several plugins.
    private val singlePlugin = source?.loadedPlugins?.singleOrNull()
    @Volatile
    private var pluginNames: MutableList<String>? = when {
        source == null -> mutableListOf()
        singlePlugin != null -> null
        else -> ArrayList(source.loadedPlugins)
    }

    /** Plugin names in installation order, with normal mutable list and iterator behavior. */
    val loadedPlugins: MutableList<String>
        get() = pluginNames ?: synchronized(this) {
            pluginNames ?: mutableListOf(requireNotNull(singlePlugin)).also { pluginNames = it }
        }

    /**
     * Compare the live wrapper with a private copy from this same wrapper.
     * Statement and cursor settings are mutable even when their references
     * never change. Compare their values, but compare callbacks by identity.
     * Database identity is final and plugin names are only diagnostic.
     */
    internal fun matchesQuerySettings(copy: KronosJdbcConfig): Boolean =
        arguments.usesBuiltInBinders() &&
            columnMappers.sharesBuiltInReaders(copy.columnMappers) &&
            statement == copy.statement &&
            configuredResultSet == copy.configuredResultSet &&
            warningPolicy == copy.warningPolicy &&
            oracleLongColumnStrategy == copy.oracleLongColumnStrategy &&
            exceptionTranslator === copy.exceptionTranslator &&
            discardConnection === copy.discardConnection

    /**
     * Captures current settings and registry order for one operation.
     *
     * Mutable settings and plugin names belong to this operation. Registry copies isolate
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
    @Volatile var fetchSize: Int? = null,
    @Volatile var maxRows: Int? = null,
    @Volatile var queryTimeoutSeconds: Int? = null,
    @Volatile var poolable: Boolean? = null,
    @Volatile var escapeProcessing: Boolean? = null,
    @Volatile var closeOnCompletion: Boolean = false
)

/** JDBC result-set characteristics requested when preparing non-generated-key statements. */
data class KronosResultSetSettings(
    @Volatile var type: Int = ResultSet.TYPE_FORWARD_ONLY,
    @Volatile var concurrency: Int = ResultSet.CONCUR_READ_ONLY,
    @Volatile var holdability: Int? = null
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
