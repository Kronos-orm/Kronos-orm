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

import com.kotlinorm.enums.KOperationType
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement

/**
 * Accept the binding snapshot owned by this execution. The stash remains shared with the originating task.
 * The connection belongs to the caller and is never retained in a context.
 */
internal fun KronosJdbcConfig.context(
    deadlineMillis: Long?,
    originalSql: String,
    jdbcSql: String,
    params: List<Any?>,
    parameterNames: List<String>,
    operationType: KOperationType,
    stash: MutableMap<String, Any?>?
): KronosStatementContext =
    KronosStatementContext(
        originalSql = originalSql,
        jdbcSql = jdbcSql,
        params = params,
        parameterNames = parameterNames,
        operationType = operationType,
        dbType = dbType,
        databaseProductName = databaseProductName,
        config = this,
        stash = stash,
        transactionDeadlineMillis = deadlineMillis
    )

/**
 * Prepare and close one JDBC statement in its caller's execution scope.
 * Keeping the driver call inside this inline block avoids compiling a second
 * hot prepareQuery method with the same connection-pool and driver code.
 * Ordinary queries and batches use the default cursor unless customized.
 */
internal inline fun <T> KronosStatementContext.withPreparedStatement(
    connection: Connection,
    generatedKeys: Boolean = false,
    keyColumn: String? = null,
    block: (PreparedStatement) -> T
): T {
    transactionDeadlineMillis?.let { checkDeadline(it) }
    val statement = when {
        // Oracle-family drivers can require a specific generated column.
        generatedKeys && keyColumn != null -> connection.prepareStatement(jdbcSql, arrayOf(keyColumn))
        generatedKeys -> connection.prepareStatement(jdbcSql, Statement.RETURN_GENERATED_KEYS)
        else -> {
            val settings = config.configuredResultSet
            if (settings == null) connection.prepareStatement(jdbcSql)
            else connection.prepareCursor(jdbcSql, settings)
        }
    }
    // Before use takes ownership, configuration failures close the statement themselves.
    return configureOrClose(statement).use(block)
}

/** Respect explicit holdability even with the default result type and concurrency. */
private fun Connection.prepareCursor(sql: String, settings: KronosResultSetSettings): PreparedStatement {
    val holdability = settings.holdability
    return when {
        holdability != null -> prepareStatement(sql, settings.type, settings.concurrency, holdability)
        settings.type != ResultSet.TYPE_FORWARD_ONLY || settings.concurrency != ResultSet.CONCUR_READ_ONLY ->
            prepareStatement(sql, settings.type, settings.concurrency)
        else -> prepareStatement(sql)
    }
}

/**
 * Apply settings before handing the statement to the caller's use block.
 * On failure JDBC has already allocated a statement. Close it here and retain
 * any cleanup error as suppressed on the original configuration failure.
 */
private fun KronosStatementContext.configureOrClose(statement: PreparedStatement): PreparedStatement {
    try {
        config.statement.fetchSize?.let { statement.fetchSize = it }
        config.statement.maxRows?.let { statement.maxRows = it }
        queryTimeout()?.let { statement.queryTimeout = it }
        config.statement.poolable?.let { statement.isPoolable = it }
        config.statement.escapeProcessing?.let { statement.setEscapeProcessing(it) }
        if (config.statement.closeOnCompletion) {
            // Optional JDBC functionality. Some drivers do not implement it.
            runCatching { statement.closeOnCompletion() }
        }
        return statement
    } catch (error: Throwable) {
        statement.closeAfterConfigurationFailure(error)
        throw error
    }
}

private fun PreparedStatement.closeAfterConfigurationFailure(error: Throwable) {
    runCatching { close() }.exceptionOrNull()?.let(error::addSuppressed)
}

/** JDBC zero is unlimited, so a transaction deadline still takes precedence. */
private fun KronosStatementContext.queryTimeout(): Int? {
    val configured = config.statement.queryTimeoutSeconds
    // Non-transactional reads have no deadline and need no clock sample.
    if (transactionDeadlineMillis == null) return configured
    val remaining = remainingTransactionTimeoutSeconds() ?: return configured
    return if (configured == null || configured == 0) remaining else minOf(configured, remaining)
}
