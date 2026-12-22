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
import com.kotlinorm.enums.TransactionIsolation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertFailsWith

class JdbcTransactionSettingsTest {
    private val connection = mockk<Connection>(relaxed = true)
    private val pool = mockk<DataSource>()
    private val wrapper: KronosJdbcWrapper

    init {
        every { pool.connection } returnsMany listOf(mockk<Connection>(relaxed = true), connection)
        every { connection.autoCommit } returns true
        wrapper = KronosJdbcWrapper(pool, DBType.Mysql)
    }

    @Test
    fun `nested default transactions do not read server isolation`() {
        wrapper.transact { wrapper.transact { 1 } }
        verify(exactly = 0) { connection.transactionIsolation }
        verify(exactly = 1) { connection.commit() }
        verify(exactly = 1) { connection.close() }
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
