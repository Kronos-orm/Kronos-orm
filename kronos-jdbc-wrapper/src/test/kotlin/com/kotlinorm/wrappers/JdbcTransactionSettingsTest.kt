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
import java.sql.SQLException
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
}
