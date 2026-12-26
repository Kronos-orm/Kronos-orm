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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowFoldingDataSourceWrapper
import com.kotlinorm.utils.knownAffectedRows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/** Kotlin shorthand for [KronosJdbcWrapper]. */
typealias KronosJdbcConnector = KronosJdbcWrapper

/**
 * JDBC implementation of the Kronos data-source wrapper.
 *
 * A wrapper owns immutable database identity and mutable configuration, snapshots that
 * configuration for each operation, binds parsed parameters, and maps result rows
 * through physical readers followed by the single logical `ValueCodec` decode boundary.
 * Connections are opened per operation unless [transact] establishes a thread-local
 * transaction; nested transactions reuse the active connection.
 *
 * @param dataSource JDBC data source used to obtain connections
 * @param databaseType optional explicit dialect; when `null`, the database product and URL are detected
 * @param configure configuration block applied after automatic database-plugin customization
 */
class KronosJdbcWrapper private constructor(
    val dataSource: DataSource,
    initialIdentity: KronosDatabaseIdentity,
    configure: KronosJdbcConfig.() -> Unit
) : KronosRowFoldingDataSourceWrapper {
    @JvmOverloads
    constructor(
        dataSource: DataSource,
        databaseType: DBType? = null,
        configure: KronosJdbcConfig.() -> Unit = {}
    ) : this(dataSource, readDatabaseIdentity(dataSource, databaseType), configure)

    override val url: String
    override val userName: String
    override val dbType: DBType
    val identity: KronosDatabaseIdentity
    val config: KronosJdbcConfig

    private val transactionContext = ThreadLocal<KronosJdbcTransaction?>()

    // This copy is never returned by config.snapshot() or given to user callbacks.
    @Volatile
    private var builtInQuerySettings: BuiltInQuerySettings? = null

    /** Only this private snapshot cannot be modified by a binder or reader. */
    private class BuiltInQuerySettings(val config: KronosJdbcConfig) {
        val defaultStatement = config.configuredResultSet == null && config.statement == defaults

        private companion object {
            val defaults = KronosStatementSettings()
        }
    }

    init {
        url = initialIdentity.url
        userName = initialIdentity.userName
        dbType = initialIdentity.dbType
        identity = initialIdentity
        config = KronosJdbcConfig(
            dbType = dbType,
            databaseProductName = identity.databaseProductName,
            url = url,
            driverName = identity.driverName
        ).also { cfg ->
            KronosJdbcPlugins.autoPlugin(dbType)?.install(cfg)
            cfg.configure()
        }
    }

    /**
     * Executes a query and decodes all rows according to the task's complete target type.
     *
     * @return decoded rows in result-set order; an empty list when no rows are returned
     */
    override fun toList(task: KAtomicQueryTask): List<Any?> =
        query(task) { resultSet, queryTask, context ->
            KronosResultMappers.toList(resultSet, queryTask, context)
        }

    /** Maps each active JDBC row through [mapper] without materializing the task target type first. */
    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> =
        query(task) { resultSet, queryTask, context ->
            KronosResultMappers.toList(resultSet, queryTask, context, mapper)
        }

    /** Reduce within the normal statement lifetime, including transaction and error handling. */
    override fun <A> foldRows(task: KAtomicQueryTask, initial: A, operation: (A, KronosRow) -> A): A =
        query(task) { resultSet, queryTask, context ->
            KronosResultMappers.foldRows(resultSet, queryTask, context, initial, operation)
        }

    /**
     * Executes a query and returns its first decoded row.
     *
     * @return first row, or `null` when the result set is empty
     */
    override fun first(task: KAtomicQueryTask): Any? =
        query(task) { resultSet, queryTask, context ->
            KronosResultMappers.first(resultSet, queryTask, context)
        }

    /** Maps at most the first active JDBC row through [mapper]. */
    override fun <T> first(
        task: KAtomicQueryTask,
        mapper: (KronosRow) -> T
    ): KronosRowFirstResult<T> =
        query(task) { resultSet, queryTask, context ->
            KronosResultMappers.first(resultSet, queryTask, context, mapper)
        }

    /**
     * Executes one mutation task and optionally reads generated keys requested by the task.
     *
     * @return JDBC-reported affected-row count
     */
    override fun update(task: KAtomicActionTask): Int {
        task.lastInsertId = null
        task.generatedKeys.clear()
        val parsed = task.parsed()
        return withConnection { connection, settings, deadline ->
            val originalSql = parsed.originalSql
            val jdbcSql = parsed.jdbcSql
            val values = parsed.jdbcValuesForExecution()
            val context = settings.context(
                deadlineMillis = deadline,
                originalSql = originalSql,
                jdbcSql = jdbcSql,
                params = values.toList(),
                parameterNames = parsed.jdbcNamesForExecution(),
                operationType = task.operationType,
                stash = task.stash
            )
            executeWithTranslation(context) {
                val returnGeneratedKeys = shouldReturnGeneratedKeys(task)
                val column = task.generatedKeyField?.columnName
                    ?.takeIf { returnGeneratedKeys && context.isOracleFamily }?.uppercase()
                context.withPreparedStatement(connection, returnGeneratedKeys, column) { statement ->
                    context.config.arguments.bind(statement, values, context)
                    // Binding may run custom code after statement preparation.
                    context.transactionDeadlineMillis?.let { checkDeadline(it) }
                    val start = System.nanoTime()
                    val affected = statement.executeUpdate()
                    context.elapsedNanos = System.nanoTime() - start
                    context.affectedRows = affected
                    if (returnGeneratedKeys) {
                        readGeneratedKeys(statement, context, task)
                    }
                    context.collectWarnings(statement.warnings)
                    statement.clearWarnings()
                    affected
                }
            }
        }
    }

    /**
     * Validate the complete batch before sending any chunk. Multiple statements share a transaction.
     *
     * @return one JDBC update count per batch entry; empty when the task has no entries
     */
    override fun batchUpdate(task: KronosAtomicBatchTask): IntArray {
        task.lastInsertId = null
        task.generatedKeys.clear()
        val plan = task.planBatch() ?: return IntArray(0)
        if (plan.chunks.size == 1) return executeBatch(task, plan)
        return transact { executeBatch(task, plan) }
    }

    /**
     * Bind each chunk with a fresh statement and preserve driver counts in source order.
     * A failed or incomplete batch aborts the transaction before reporting success.
     */
    private fun executeBatch(task: KronosAtomicBatchTask, plan: KronosAtomicBatchTask.BatchPlan): IntArray =
        withConnection { connection, settings, deadline ->
            val context = settings.context(
                deadline, task.sql, plan.jdbcSql, emptyList(), plan.names, task.operationType, task.stash
            )
            context.attributes["batchSize"] = plan.size
            executeWithTranslation(context) {
                val counts = IntArray(plan.size)
                val start = System.nanoTime()
                var known = 0
                for (chunk in plan.chunks) {
                    context.withPreparedStatement(connection) { statement ->
                        for (index in chunk) {
                            context.config.arguments.bind(statement, plan.values(index), context)
                            statement.addBatch()
                        }
                        context.transactionDeadlineMillis?.let { checkDeadline(it) }
                        val results = statement.executeBatch()
                        check(results.size == chunk.count()) { "Incomplete JDBC batch result" }
                        known += results.knownAffectedRows()
                        results.copyInto(counts, chunk.first)
                        context.collectWarnings(statement.warnings)
                        statement.clearWarnings()
                    }
                }
                context.elapsedNanos = System.nanoTime() - start
                context.affectedRows = known
                counts
            }
        }

    /**
     * Runs [block] inside a transaction with optional isolation and timeout settings.
     *
     * A successful block is committed. Any thrown exception triggers rollback, with rollback
     * failures attached as suppressed exceptions; the original exception is then rethrown.
     * Nested calls reuse the active transaction and do not commit independently.
     *
     * @param isolation isolation level to apply for the transaction, or `null` to preserve the connection default
     * @param timeout transaction timeout in seconds, or `null` for no wrapper deadline
     * @param block transaction-scoped operations
     * @return the value returned by [block]
     */
    override fun <T> transact(
        isolation: TransactionIsolation?,
        timeout: Int?,
        block: TransactionScope.() -> T
    ): T {
        transactionContext.get()?.let { active ->
            return TransactionScope(active.connection).block()
        }

        require(timeout == null || timeout >= 0) { "Transaction timeout must be non-negative" }
        return dataSource.connection.use { connection ->
            val originalAutoCommit = connection.autoCommit
            val originalIsolation = isolation?.let { connection.transactionIsolation }
            val deadline = timeout?.let { System.currentTimeMillis() + it * 1000L }
            transactionContext.set(KronosJdbcTransaction(connection, deadline))
            var failure: Throwable? = null
            var resolved = false
            try {
                // A pool may already supply the requested state. Some drivers send a
                // session command even for an unchanged isolation level. Cleanup still
                // restores the original values after user SQL or a failed setup.
                if (originalAutoCommit) connection.autoCommit = false
                if (isolation != null && originalIsolation != isolation.level) {
                    connection.transactionIsolation = isolation.level
                }
                val result = TransactionScope(connection).block()
                deadline?.let { checkDeadline(it) }
                connection.commit()
                resolved = true
                result
            } catch (error: Throwable) {
                failure = error
                try {
                    connection.rollback()
                    resolved = true
                } catch (rollback: Throwable) {
                    error.addSuppressed(rollback)
                    // A pending transaction may commit on any state reset. Evict it first.
                    runCatching { config.discardConnection(connection) }.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            } finally {
                transactionContext.remove()
                if (resolved) {
                    restoreConnection(connection, originalIsolation, originalAutoCommit, failure)
                }
            }
        }
    }

    /**
     * Reset only after commit or rollback succeeded. Try both settings independently
     * and retain cleanup errors on the original failure when one exists.
     */
    private fun restoreConnection(connection: Connection, isolation: Int?, autoCommit: Boolean, failure: Throwable?) {
        var primary = failure
        try {
            if (isolation != null) connection.transactionIsolation = isolation
        } catch (cleanup: Throwable) {
            if (primary == null) primary = cleanup else primary.addSuppressed(cleanup)
        }
        try {
            connection.autoCommit = autoCommit
        } catch (cleanup: Throwable) {
            if (primary == null) primary = cleanup else primary.addSuppressed(cleanup)
        }
        if (failure == null && primary != null) throw primary
    }

    /**
     * Resolve the SQL layout before checkout, then capture operation-local
     * settings, parameter values and diagnostics. Only the JDBC execution
     * belongs inside exception translation. Connection cleanup remains outside.
     */
    private fun <T> query(
        task: KAtomicQueryTask,
        mapper: (ResultSet, KAtomicQueryTask, KronosStatementContext) -> T
    ): T {
        // The cached layout has no captured parameters, connection or task.
        // Resolve the current list width or custom parser before acquiring a connection.
        if (task !is KronosAtomicQueryTask) return parsedQuery(task, mapper)
        val layout = NamedParameterUtils.jdbcLayout(task) ?: return parsedQuery(task, mapper)
        return withConnection(query = true) { connection, settings, deadline ->
            // Keep map reads outside the exception translator and after checkout.
            val values = layout.values(task.paramMap)
            // A renderer layout supplies a detached array owned by this execution.
            // Only built-in binders and readers can share it with diagnostics.
            val shared = builtInQuerySettings?.takeIf { it.config === settings }
            val params = if (shared != null) values.asList() else values.toList()
            val context = settings.context(
                deadline, layout.originalSql, layout.jdbcSql, params, layout.names, task.operationType, task.stash
            )
            executeQuery(connection, context, values, task, mapper, shared)
        }
    }

    /**
     * Parse before borrowing, but read a custom parser's execution values only
     * after checkout. Its array may be shared, so always detach diagnostics.
     */
    private fun <T> parsedQuery(
        task: KAtomicQueryTask,
        mapper: (ResultSet, KAtomicQueryTask, KronosStatementContext) -> T
    ): T {
        val parsed = task.parsed()
        return withConnection(query = true) { connection, settings, deadline ->
            val originalSql = parsed.originalSql
            val jdbcSql = parsed.jdbcSql
            val values = parsed.jdbcValuesForExecution()
            val names = parsed.jdbcNamesForExecution()
            val context = settings.context(
                deadline, originalSql, jdbcSql, values.toList(), names, task.operationType, task.stash
            )
            val shared = builtInQuerySettings?.takeIf { it.config === settings }
            executeQuery(connection, context, values, task, mapper, shared)
        }
    }

    /**
     * A default cursor without a transaction deadline needs no setters.
     * Bind, read and close inside translation even on this shorter path.
     */
    private fun <T> executeQuery(
        connection: Connection,
        context: KronosStatementContext,
        values: Array<Any?>,
        task: KAtomicQueryTask,
        mapper: (ResultSet, KAtomicQueryTask, KronosStatementContext) -> T,
        shared: BuiltInQuerySettings?
    ): T {
        if (shared == null || !shared.defaultStatement || context.transactionDeadlineMillis != null) {
            return executeConfiguredQuery(connection, context, values, task, mapper)
        }
        return executeWithTranslation(context) {
            connection.prepareStatement(context.jdbcSql).use { statement ->
                if (values.isNotEmpty()) context.config.arguments.bind(statement, values, context)
                readRows(task, statement, context, mapper)
            }
        }
    }

    /** Retain JDBC options, pre-prepare deadline checks and cleanup on setter failure. */
    private fun <T> executeConfiguredQuery(
        connection: Connection,
        context: KronosStatementContext,
        values: Array<Any?>,
        task: KAtomicQueryTask,
        mapper: (ResultSet, KAtomicQueryTask, KronosStatementContext) -> T
    ): T = executeWithTranslation(context) {
        context.withPreparedStatement(connection) { statement ->
            if (values.isNotEmpty()) context.config.arguments.bind(statement, values, context)
            readRows(task, statement, context, mapper)
        }
    }

    /**
     * Keep the cursor lifetime separate from connection and statement acquisition.
     * Start timing only after binding and collect cursor warnings before statement
     * warnings. Both must be sampled while the result set is open. A mapper failure
     * closes the cursor before propagating through the statement translation boundary.
     */
    private fun <T> readRows(
        task: KAtomicQueryTask,
        statement: PreparedStatement,
        context: KronosStatementContext,
        mapper: (ResultSet, KAtomicQueryTask, KronosStatementContext) -> T
    ): T {
        context.transactionDeadlineMillis?.let { checkDeadline(it) }
        val start = System.nanoTime()
        return statement.executeQuery().use { resultSet ->
            val value = mapper(resultSet, task, context)
            context.collectWarnings(resultSet.warnings)
            resultSet.clearWarnings()
            // Preserve the existing elapsed time contract, excluding statement warnings.
            context.elapsedNanos = System.nanoTime() - start
            context.collectWarnings(statement.warnings)
            statement.clearWarnings()
            value
        }
    }

    /**
     * Share an operation-independent copy only when no extension receives the
     * statement context. Row callbacks see a row, codecs see values and metadata,
     * and the SQL translator sees SQL, parameters and the exception. Custom JDBC
     * binders and readers can mutate or retain context.config and need a fresh copy.
     */
    private fun querySettings(): KronosJdbcConfig {
        val cached = builtInQuerySettings
        if (cached != null && config.matchesQuerySettings(cached.config)) return cached.config

        // Check the detached registries after copying. A registration racing with
        // the copy must never publish an extension's mutable settings to other calls.
        val current = config.snapshot()
        if (current.arguments.usesBuiltInBinders() && config.columnMappers.sharesBuiltInReaders(current.columnMappers)) {
            builtInQuerySettings = BuiltInQuerySettings(current)
        } else if (cached != null) {
            builtInQuerySettings = null
        }
        return current
    }

    /**
     * Capture settings before any pool callback. Only connections borrowed
     * here belong to this scope. The outer transaction alone commits, rolls
     * back and closes its shared connection. Kotlin's nullable use keeps pool
     * close failures outside SQL translation and suppresses secondary errors.
     */
    private inline fun <T> withConnection(
        query: Boolean = false,
        block: (Connection, KronosJdbcConfig, Long?) -> T
    ): T {
        val transaction = transactionContext.get()
        val settings = if (query) querySettings() else config.snapshot()
        val connection = transaction?.connection ?: dataSource.connection
        val owned = if (transaction == null) connection else null
        return owned.use { block(connection, settings, transaction?.deadlineMillis) }
    }

    private inline fun <T> executeWithTranslation(context: KronosStatementContext, block: () -> T): T {
        return try {
            block()
        } catch (exception: SQLException) {
            throw context.config.exceptionTranslator.translate(context.jdbcSql, context.params, exception)
        }
    }

    private fun shouldReturnGeneratedKeys(task: KAtomicActionTask): Boolean =
        task.operationType == KOperationType.INSERT &&
            task.generatedKeyField != null

    private fun readGeneratedKeys(
        statement: PreparedStatement,
        context: KronosStatementContext,
        task: KAtomicActionTask
    ) {
        statement.generatedKeys.use { keys ->
            while (keys.next()) {
                context.generatedKeys.add(context.config.columnMappers.readJdbcValue(keys, 1, context))
            }
        }
        if (context.generatedKeys.isEmpty()) return

        task.generatedKeys.addAll(context.generatedKeys)
        val firstKey = context.generatedKeys.first()
        val lastInsertId = when (firstKey) {
            is Number -> firstKey.toLong()
            else -> firstKey?.toString()?.toLongOrNull()
        }
        if (lastInsertId != null) {
            task.lastInsertId = lastInsertId
        }
    }

    private fun KronosJdbcPlugin.install(config: KronosJdbcConfig) {
        customize(config)
        config.loadedPlugins.add(name)
    }

    private data class KronosJdbcTransaction(
        val connection: Connection,
        val deadlineMillis: Long?
    )

    companion object {
        private fun readDatabaseIdentity(
            dataSource: DataSource,
            databaseType: DBType?
        ): KronosDatabaseIdentity = dataSource.connection.use { connection ->
            val metaData = connection.metaData
            val productName = metaData.databaseProductName.orEmpty()
            val url = metaData.url.orEmpty()
            val dbType = databaseType ?: KronosJdbcPlugins.detectDbType(productName, url)
            KronosDatabaseIdentity(
                dbType = dbType,
                databaseProductName = productName,
                url = url,
                userName = metaData.userName.orEmpty(),
                driverName = metaData.driverName.orEmpty()
            )
        }
    }
}
