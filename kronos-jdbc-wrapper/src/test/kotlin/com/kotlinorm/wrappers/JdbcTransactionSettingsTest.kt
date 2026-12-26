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

import com.kotlinorm.Kronos
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.TransactionIsolation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.SQLWarning
import java.sql.Types
import javax.sql.DataSource
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class JdbcTransactionSettingsTest {
    private val connection = mockk<Connection>(relaxed = true)
    private val pool = mockk<DataSource>()
    private val wrapper: KronosJdbcWrapper

    init {
        every { pool.connection } returnsMany listOf(mockk<Connection>(relaxed = true), connection)
        every { connection.autoCommit } returns true
        wrapper = KronosJdbcWrapper(pool, DBType.Mysql)
    }

    /** All entry points preserve the exact result type, including a successful null result. */
    @Test
    fun typedResultsSurviveNestedTransactions() {
        val count: Int = wrapper.transact { Kronos.transact(wrapper) { 42 } }
        val absent: String? = with(wrapper) { Kronos.transact<String?> { null } }
        assertEquals(42, count)
        assertEquals(null, absent)
        verify(exactly = 2) { connection.commit() }
    }

    /**
     * The first JDBC error keeps its SQLState even when closing the statement
     * also fails. The pool must receive the connection after both resources close.
     */
    @Test
    fun queryFailureClosesResourcesInsideTranslationBoundary() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val result = mockk<ResultSet>(relaxed = true)
        val readError = SQLException("read failure", "08006")
        val closeError = SQLException("close failure", "42000")
        every { connection.prepareStatement("SELECT 1") } returns statement
        every { statement.executeQuery() } returns result
        every { result.next() } throws readError
        every { statement.close() } throws closeError

        // The cursor error is primary; statement cleanup is a suppressed exception.
        val translated = assertFailsWith<KronosConnectionException> {
            wrapper.toList(KronosAtomicQueryTask("SELECT 1", targetType = typeOf<Int>()))
        }
        assertSame(readError, translated.cause)
        assertSame(closeError, readError.suppressed.single())
        verifyOrder {
            result.close()
            statement.close()
            connection.close()
        }
    }

    /**
     * Binding happens after statement configuration, before the result set
     * exists. A failing setter still closes the statement inside translation
     * and the driver receives no execution request.
     */
    @Test
    fun queryBindFailureKeepsDiagnosticsAndClosesTheStatement() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val bindFailure = SQLException("failed to bind", "08006")
        val closeFailure = SQLException("failed to close")
        every { connection.prepareStatement("SELECT ?") } returns statement
        every { statement.setInt(1, 7) } throws bindFailure
        every { statement.close() } throws closeFailure

        val task = KronosAtomicQueryTask("SELECT :n", mapOf("n" to 7), targetType = typeOf<Int>())
        val failure = assertFailsWith<KronosConnectionException> { wrapper.first(task) }
        assertSame(bindFailure, failure.cause)
        assertSame(closeFailure, bindFailure.suppressed.single())
        assertEquals("SELECT ?", failure.sql)
        assertEquals(listOf<Any?>(7), failure.params)
        verify(exactly = 0) { statement.executeQuery() }
        verifyOrder {
            statement.setInt(1, 7)
            statement.close()
            connection.close()
        }
    }

    /**
     * IGNORE retains all warnings for diagnostics, including on an empty
     * result. Both JDBC objects must still be open when their chains are read.
     */
    @Test
    fun queryCollectsBothWarningChainsBeforeResourceCleanup() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val result = mockk<ResultSet>(relaxed = true)
        val head = SQLWarning("cursor")
        val tail = SQLWarning("cursor detail")
        head.nextWarning = tail
        val driver = SQLWarning("statement")
        every { connection.prepareStatement("SELECT ?") } returns statement
        every { statement.executeQuery() } returns result
        every { result.next() } returns false
        every { result.warnings } returns head
        every { statement.warnings } returns driver
        var captured: KronosStatementContext? = null
        wrapper.config.arguments.register(KronosArgumentFactory { _, context ->
            captured = context
            null
        })

        val task = KronosAtomicQueryTask("SELECT :n", mapOf("n" to 7), targetType = typeOf<Int>())
        assertEquals(emptyList(), wrapper.toList(task))
        val context = checkNotNull(captured)
        assertEquals(listOf(head, tail, driver), context.warnings)
        assertEquals(0, context.returnedRows)
        verifyOrder {
            result.warnings
            result.clearWarnings()
            statement.warnings
            statement.clearWarnings()
            result.close()
            statement.close()
            connection.close()
        }
    }

    /**
     * Returning an owned connection happens outside SQL translation. A pool
     * failure after a successful read must remain the original SQLException.
     */
    @Test
    fun closingAQueryConnectionDoesNotTranslatePoolFailures() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val result = mockk<ResultSet>(relaxed = true)
        val poolFailure = SQLException("pool close failed", "08006")
        every { connection.prepareStatement("SELECT 1") } returns statement
        every { statement.executeQuery() } returns result
        every { statement.warnings } returns null
        every { result.next() } returns false
        every { result.warnings } returns null
        every { connection.close() } throws poolFailure

        assertSame(poolFailure, assertFailsWith<SQLException> {
            wrapper.toList(KronosAtomicQueryTask("SELECT 1", targetType = typeOf<Int>()))
        })
        verifyOrder {
            result.close()
            statement.close()
            connection.close()
        }
    }

    /**
     * A failed JDBC setter leaves a statement outside the normal use block.
     * Its close failure belongs to the driver error. The outer connection
     * close failure belongs to the translated error seen by the caller.
     */
    @Test
    fun configurationFailurePreservesBothCleanupErrors() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val settingError = SQLException("invalid fetch size", "08006")
        val statementError = SQLException("statement cleanup")
        val poolError = SQLException("pool cleanup")
        wrapper.config.statement.fetchSize = 33
        every { connection.prepareStatement("SELECT 1") } returns statement
        every { statement.fetchSize = 33 } throws settingError
        every { statement.close() } throws statementError
        every { connection.close() } throws poolError

        val failure = assertFailsWith<KronosConnectionException> {
            wrapper.first(KronosAtomicQueryTask("SELECT 1", targetType = typeOf<Int>()))
        }
        assertSame(settingError, failure.cause)
        assertSame(statementError, settingError.suppressed.single())
        assertSame(poolError, failure.suppressed.single())
        verify(exactly = 0) { statement.executeQuery() }
        verifyOrder {
            statement.close()
            connection.close()
        }
    }

    /**
     * A plugin can report a warning before the driver returns a result.
     * Even when the cursor reports no warnings, THROW must raise the first
     * recorded warning. Only the transaction may release the connection.
     */
    @Test
    fun pluginWarningRollsBackBeforeReleasingTheTransactionConnection() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val result = mockk<ResultSet>(relaxed = true)
        val warning = SQLWarning("binding warning")
        wrapper.config.warningPolicy = KronosSqlWarningPolicy.THROW
        wrapper.config.arguments.register(KronosArgumentFactory { _, context ->
            context.warnings.add(warning)
            null
        })
        every { connection.prepareStatement("SELECT ?") } returns statement
        every { statement.executeQuery() } returns result
        every { result.next() } returns false
        every { result.warnings } returns null

        val task = KronosAtomicQueryTask("SELECT :n", mapOf("n" to 1), targetType = typeOf<Int>())
        val failure = assertFailsWith<KronosSqlWarningException> {
            wrapper.transact { wrapper.toList(task) }
        }
        assertSame(warning, failure.cause)
        verify(exactly = 1) { connection.close() }
        verifyOrder {
            result.close()
            statement.close()
            connection.rollback()
            connection.close()
        }
    }

    /**
     * Under THROW a clean read must leave the shared connection open for a
     * following statement. The transaction applies the same deadline to both.
     */
    @Test
    fun readAndWriteShareAnOwnedTransactionUntilCommit() {
        val query = mockk<PreparedStatement>(relaxed = true)
        val write = mockk<PreparedStatement>(relaxed = true)
        val result = mockk<ResultSet>(relaxed = true)
        wrapper.config.warningPolicy = KronosSqlWarningPolicy.THROW
        every { connection.prepareStatement("SELECT 1") } returns query
        every { query.executeQuery() } returns result
        every { result.next() } returns false
        every { result.warnings } returns null
        every { query.warnings } returns null
        every { connection.prepareStatement("DELETE FROM t") } returns write
        every { write.executeUpdate() } returns 3
        every { write.warnings } returns null

        val count = wrapper.transact(timeout = 60) {
            wrapper.first(KronosAtomicQueryTask("SELECT 1", targetType = typeOf<Int>()))
            wrapper.update(KronosAtomicActionTask("DELETE FROM t"))
        }
        assertEquals(3, count)
        verify(exactly = 1) { connection.close() }
        verifyOrder {
            query.queryTimeout = match { it in 1..60 }
            result.close()
            query.close()
            write.queryTimeout = match { it in 1..60 }
            write.close()
            connection.commit()
            connection.close()
        }
    }

    /** JDBC zero means unlimited. A transaction deadline still limits the statement. */
    @Test
    fun zeroConfiguredTimeoutCannotDisableTheTransactionDeadline() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        every { connection.prepareStatement("DELETE FROM t") } returns statement
        every { statement.warnings } returns null
        every { statement.executeUpdate() } returns 7
        wrapper.config.statement.queryTimeoutSeconds = 0
        val affected: Int = wrapper.transact(timeout = 60) { wrapper.update(KronosAtomicActionTask("DELETE FROM t")) }
        assertEquals(7, affected)
        verify(exactly = 1) { statement.queryTimeout = match { it in 1..60 } }
        verify(exactly = 1) { connection.commit() }
    }

    /** The first operation must not prepare a statement once its transaction has expired. */
    @Test
    fun expiredTransactionRejectsStatementBeforePreparation() {
        assertFailsWith<KronosJdbcException> {
            wrapper.transact(timeout = 0) { wrapper.update(KronosAtomicActionTask("DELETE FROM t")) }
        }
        verify(exactly = 0) { connection.prepareStatement("DELETE FROM t") }
        verify(exactly = 1) { connection.rollback() }
    }

    @Test
    fun `nested default transactions do not read server isolation`() {
        wrapper.transact { wrapper.transact { 1 } }
        verify(exactly = 0) { connection.transactionIsolation }
        verify(exactly = 1) { connection.commit() }
        verify(exactly = 1) { connection.close() }
    }

    /** Reuse pool defaults at entry but restore both settings after user SQL has run. */
    @Test
    fun matchingPoolSettingsDoNotIssueSetupCommands() {
        every { connection.autoCommit } returns false
        every { connection.transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
        wrapper.transact(TransactionIsolation.READ_COMMITTED) { 1 }
        verify(exactly = 1) { connection.autoCommit = false }
        verify(exactly = 1) { connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED }
        verifyOrder {
            connection.commit()
            connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            connection.autoCommit = false
            connection.close()
        }
    }

    /**
     * A range update takes its row count directly from executeUpdate. The wrapper
     * must not borrow another connection, inspect metadata or request generated keys.
     */
    @Test
    fun rangeUpdateReusesTransactionAndReturnsTheDriverCount() {
        val sql = "UPDATE t SET name = :name WHERE id >= :lo AND id < :hi"
        val jdbc = "UPDATE t SET name = ? WHERE id >= ? AND id < ?"
        val statement = mockk<PreparedStatement>(relaxed = true)
        every { connection.prepareStatement(jdbc) } returns statement
        every { statement.executeUpdate() } returns 100
        every { statement.warnings } returns null
        val task = KronosAtomicActionTask(sql, mapOf("name" to "changed", "lo" to 10001, "hi" to 10101))
        assertEquals(100, wrapper.transact { wrapper.update(task) })

        // One connection initializes database identity. Only one more is borrowed.
        verify(exactly = 2) { pool.connection }
        verify(exactly = 0) { connection.metaData }
        verify(exactly = 0) { connection.transactionIsolation }
        verify(exactly = 0) { statement.parameterMetaData }
        verify(exactly = 0) { statement.generatedKeys }
        verify(exactly = 0) { statement.updateCount }
        verify(exactly = 1) { connection.prepareStatement(jdbc) }
        verify(exactly = 1) { statement.executeUpdate() }
        verifyOrder {
            connection.autoCommit = false
            statement.executeUpdate()
            statement.close()
            connection.commit()
            connection.autoCommit = true
            connection.close()
        }
    }

    /** Read the old isolation once and restore it after rollback before returning to the pool. */
    @Test
    fun `explicit isolation survives a failed write`() {
        every { connection.transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
        assertFailsWith<SQLException> {
            wrapper.transact(TransactionIsolation.SERIALIZABLE) { throw SQLException("write failed") }
        }
        verifyOrder {
            connection.transactionIsolation
            connection.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
            connection.rollback()
            connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            connection.autoCommit = true
            connection.close()
        }
    }

    @Test
    fun `setup failure returns the connection without entering a transaction`() {
        every { connection.transactionIsolation } throws SQLException("disconnected")
        assertFailsWith<SQLException> { wrapper.transact(TransactionIsolation.READ_COMMITTED) { 1 } }
        verify(exactly = 1) { connection.close() }
        verify(exactly = 0) { connection.commit() }
    }

    /** Snapshots with a single plugin remain independent even if nobody has read the list yet. */
    @Test
    fun defaultSnapshotsMaterializeIndependentCursorSettingsAndPluginLists() {
        val snapshot = wrapper.config.snapshot()
        wrapper.config.loadedPlugins.clear()
        wrapper.config.resultSet.concurrency = ResultSet.CONCUR_UPDATABLE
        assertEquals(ResultSet.CONCUR_READ_ONLY, snapshot.resultSet.concurrency)
        assertEquals(listOf("mysql"), snapshot.loadedPlugins)

        // A nested snapshot sees the current values without retaining either mutable collection.
        val nested = snapshot.snapshot()
        snapshot.loadedPlugins.iterator().apply {
            next()
            remove()
        }
        snapshot.resultSet.type = ResultSet.TYPE_SCROLL_INSENSITIVE
        assertEquals(listOf("mysql"), nested.loadedPlugins)
        assertEquals(ResultSet.TYPE_FORWARD_ONLY, nested.resultSet.type)
        assertEquals(emptyList<String>(), wrapper.config.loadedPlugins)
    }

    /**
     * A data source may change settings during checkout. Preparation and argument
     * factories must still observe the snapshot captured before that callback.
     */
    @Test
    fun queryPreservesSnapshotAndTypedNullHintsAcrossCheckout() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val cursor = mockk<ResultSet>(relaxed = true)
        every { statement.executeQuery() } returns cursor
        every { statement.warnings } returns null
        every { cursor.warnings } returns null
        every { cursor.next() } returnsMany listOf(true, false)
        val metadata = mockk<ResultSetMetaData>()
        every { cursor.metaData } returns metadata
        every { metadata.columnCount } returns 1
        every { metadata.getColumnLabel(1) } returns "n"
        every { cursor.getObject(1) } returns null
        every { connection.prepareStatement("SELECT ? AS n") } returns statement

        val stash = JdbcParameterTypeHints.stashFor(mapOf("n" to Types.INTEGER))
        val task = KronosAtomicQueryTask(
            "SELECT :n AS n", mapOf("n" to null), targetType = typeOf<Int?>(), stash = stash
        )
        var captured: KronosStatementContext? = null
        wrapper.config.arguments.register(KronosArgumentFactory { _, context ->
            captured = context
            null
        })
        every { pool.connection } answers {
            wrapper.config.resultSet.holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT
            wrapper.config.loadedPlugins.add("later")
            connection
        }

        // The null cell is a real row. Binding and reader callbacks share one live context.
        assertEquals(listOf<Any?>(null), wrapper.toList(task))
        val context = checkNotNull(captured)
        assertSame(stash, context.stash)
        assertEquals(listOf("mysql"), context.config.loadedPlugins)
        assertEquals(null, context.config.resultSet.holdability)
        assertEquals(1, context.returnedRows)
        verify(exactly = 1) { statement.setNull(1, Types.INTEGER) }
        verifyOrder {
            cursor.clearWarnings()
            statement.clearWarnings()
            cursor.close()
            statement.close()
            connection.close()
        }
    }

    /** Explicit holdability always selects the matching overload, even on a first-row query. */
    @Test
    fun firstQueryHonorsExplicitCursorOptionsAndDoesNotReadAhead() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        val cursor = mockk<ResultSet>(relaxed = true)
        val options = KronosResultSetSettings(
            ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY, ResultSet.CLOSE_CURSORS_AT_COMMIT
        )
        wrapper.config.resultSet = options
        every {
            connection.prepareStatement("SELECT 7", options.type, options.concurrency, ResultSet.CLOSE_CURSORS_AT_COMMIT)
        } returns statement
        every { statement.executeQuery() } returns cursor
        every { statement.warnings } returns null
        every { cursor.warnings } returns null
        every { cursor.next() } returns true
        val metadata = mockk<ResultSetMetaData>()
        every { cursor.metaData } returns metadata
        every { metadata.columnCount } returns 1
        every { metadata.getColumnLabel(1) } returns "n"
        every { cursor.getObject(1) } returns 7
        assertEquals(7, wrapper.first(KronosAtomicQueryTask("SELECT 7", targetType = typeOf<Int>())))
        verify(exactly = 1) { cursor.next() }
        verify(exactly = 0) { connection.prepareStatement("SELECT 7") }
    }
}
