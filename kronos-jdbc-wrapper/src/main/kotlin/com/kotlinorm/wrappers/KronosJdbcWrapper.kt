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

import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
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
 * configuration for each statement handle, binds parsed parameters, and maps result rows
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
) : KronosRowMappingDataSourceWrapper {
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
        query(task) { resultSet, context ->
            KronosResultMappers.toList(resultSet, task, context)
        }

    /** Maps each active JDBC row through [mapper] without materializing the task target type first. */
    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> =
        query(task) { resultSet, context ->
            KronosResultMappers.toList(resultSet, task, context, mapper)
        }

    /**
     * Executes a query and returns its first decoded row.
     *
     * @return first row, or `null` when the result set is empty
     */
    override fun first(task: KAtomicQueryTask): Any? =
        query(task) { resultSet, context ->
            KronosResultMappers.first(resultSet, task, context)
        }

    /** Maps at most the first active JDBC row through [mapper]. */
    override fun <T> first(
        task: KAtomicQueryTask,
        mapper: (KronosRow) -> T
    ): KronosRowFirstResult<T> =
        query(task) { resultSet, context ->
            KronosResultMappers.first(resultSet, task, context, mapper)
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
        return withHandle { handle ->
            val context = handle.context(
                originalSql = parsed.originalSql,
                jdbcSql = parsed.jdbcSql,
                params = parsed.jdbcParamList,
                parameterNames = parsed.jdbcParameterNames,
                operationType = task.operationType,
                stash = task.stash
            )
            executeWithTranslation(context) {
                val returnGeneratedKeys = shouldReturnGeneratedKeys(task)
                val generatedKeyColumn = task.generatedKeyField?.columnName
                    ?.takeIf { returnGeneratedKeys && handle.config.dbType in setOf(DBType.Oracle, DBType.DM8) }
                    ?.uppercase()
                handle.prepareStatement(context, returnGeneratedKeys, generatedKeyColumn).use { statement ->
                    context.config.arguments.bind(statement, parsed.jdbcParamList, context)
                    // Binding may run custom code after statement preparation.
                    context.transactionDeadlineMillis?.let { checkDeadline(it) }
                    val start = System.nanoTime()
                    val affected = statement.executeUpdate()
                    context.elapsedNanos = System.nanoTime() - start
                    context.affectedRows = affected
                    if (returnGeneratedKeys) {
                        readGeneratedKeys(statement, context, task)
                    }
                    handle.collectWarnings(context, statement.warnings)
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
        withHandle { handle ->
            val context = handle.context(task.sql, plan.jdbcSql, emptyArray(), plan.names, task.operationType, task.stash)
            context.attributes["batchSize"] = plan.size
            executeWithTranslation(context) {
                val counts = IntArray(plan.size)
                val start = System.nanoTime()
                var known = 0
                for (chunk in plan.chunks) {
                    handle.prepareStatement(context, returnGeneratedKeys = false).use { statement ->
                        for (index in chunk) {
                            context.config.arguments.bind(statement, plan.values(index), context)
                            statement.addBatch()
                        }
                        context.transactionDeadlineMillis?.let { checkDeadline(it) }
                        val results = statement.executeBatch()
                        check(results.size == chunk.count()) { "Incomplete JDBC batch result" }
                        known += results.knownAffectedRows()
                        results.copyInto(counts, chunk.first)
                        handle.collectWarnings(context, statement.warnings)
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
     * Acquire the handle only after parsing succeeds. Its lifetime covers both the
     * statement and cursor, but returning a connection to the pool is outside statement
     * error translation. Materialize lazy arguments once for diagnostics and binding.
     */
    private fun <T> query(task: KAtomicQueryTask, mapper: (ResultSet, KronosStatementContext) -> T): T {
        val parsed = task.parsed()
        return withHandle { handle ->
            // Preserve SQL and parameter order even if task accessors have side effects.
            val originalSql = parsed.originalSql
            val jdbcSql = parsed.jdbcSql
            val values = parsed.jdbcParamList
            val context = handle.context(
                originalSql = originalSql,
                jdbcSql = jdbcSql,
                params = values,
                parameterNames = parsed.jdbcParameterNames,
                operationType = task.operationType,
                stash = task.stash
            )
            handle.executeQuery(context, values, mapper)
        }
    }

    /**
     * Isolate the prepared statement's lifetime from the outer handle's cleanup.
     * Keeping the two use blocks in separate methods avoids compiling nested
     * catch/finally paths together. A failed close still belongs to the SQL operation.
     */
    private fun <T> KronosJdbcHandle.executeQuery(
        context: KronosStatementContext,
        values: Array<Any?>,
        mapper: (ResultSet, KronosStatementContext) -> T
    ): T = executeWithTranslation(context) {
        prepareStatement(context, returnGeneratedKeys = false).use { statement ->
            // Use the handle snapshot so concurrent wrapper changes affect only later queries.
            context.config.arguments.bind(statement, values, context)
            readRows(statement, context, mapper)
        }
    }

    /**
     * Keep the cursor lifetime separate from connection and statement acquisition.
     * Start timing only after binding and collect cursor warnings before statement
     * warnings. Both must be sampled while the result set is open. A mapper failure
     * closes the cursor before propagating through the statement translation boundary.
     */
    private fun <T> KronosJdbcHandle.readRows(
        statement: PreparedStatement,
        context: KronosStatementContext,
        mapper: (ResultSet, KronosStatementContext) -> T
    ): T {
        context.transactionDeadlineMillis?.let { checkDeadline(it) }
        val start = System.nanoTime()
        return statement.executeQuery().use { resultSet ->
            val value = mapper(resultSet, context)
            collectWarnings(context, resultSet.warnings)
            resultSet.clearWarnings()
            // Preserve the existing elapsed time contract, excluding statement warnings.
            context.elapsedNanos = System.nanoTime() - start
            collectWarnings(context, statement.warnings)
            statement.clearWarnings()
            value
        }
    }

    private inline fun <T> withHandle(block: (KronosJdbcHandle) -> T): T {
        val activeTransaction = transactionContext.get()
        val settings = config.snapshot()
        val connection = activeTransaction?.connection ?: dataSource.connection
        val handle = KronosJdbcHandle(
            connection = connection,
            config = settings,
            shouldClose = activeTransaction == null,
            transactionDeadlineMillis = activeTransaction?.deadlineMillis
        )
        return handle.use(block)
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
