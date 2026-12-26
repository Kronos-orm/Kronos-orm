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

import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.enums.DBType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.SQLWarning
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** Exercise settings changes through the public query boundary after a clean first read. */
class JdbcQuerySettingsTest {
    private val pool = mockk<DataSource>()
    private val connection = mockk<Connection>(relaxed = true)
    private val statement = mockk<PreparedStatement>(relaxed = true)
    private val result = mockk<ResultSet>(relaxed = true)
    private val task = KronosAtomicQueryTask("SELECT :n", mapOf("n" to 7), targetType = typeOf<Int>())
    private val wrapper: KronosJdbcWrapper

    init {
        // The wrapper borrows its own metadata connection during construction.
        every { pool.connection } returnsMany listOf(mockk<Connection>(relaxed = true), connection)
        every { connection.prepareStatement("SELECT ?") } returns statement
        every { statement.executeQuery() } returns result
        every { statement.warnings } returns null
        every { result.warnings } returns null
        every { result.next() } returns true
        val metadata = mockk<ResultSetMetaData>()
        every { result.metaData } returns metadata
        every { metadata.columnCount } returns 1
        every { metadata.getColumnLabel(1) } returns "n"
        every { result.getObject(1) } returns 7
        wrapper = KronosJdbcWrapper(pool, DBType.Mysql)
        wrapper.config.statement.fetchSize = 17
    }

    /** A previously default statement must pick up new settings, including setter failures. */
    @Test
    fun defaultQueryRechecksStatementSettingsAfterEachChange() {
        wrapper.config.statement.fetchSize = null
        assertEquals(7, wrapper.first(task))
        val failure = SQLException("fetch size rejected", "42000")
        val cleanup = SQLException("statement close failed")
        every { statement.fetchSize = 33 } throws failure
        every { statement.close() } throws cleanup
        wrapper.config.statement.fetchSize = 33
        val translated = assertFailsWith<KronosBadSqlGrammarException> { wrapper.first(task) }
        assertSame(failure, translated.cause)
        assertSame(cleanup, failure.suppressed.single())
        assertEquals(listOf<Any?>(7), translated.params)

        wrapper.config.statement = KronosStatementSettings()
        every { statement.close() } returns Unit
        assertEquals(7, wrapper.first(task))
        verify(exactly = 1) { statement.fetchSize = 33 }
        verify(exactly = 2) { statement.executeQuery() }
        verify(exactly = 3) { statement.close() }
        verify(exactly = 3) { connection.close() }
    }

    /**
     * An extension may edit the diagnostic list before the next slot is bound.
     * The actual JDBC values must remain independent, including repeated names.
     */
    @Test
    fun diagnosticMutationCannotChangeSubsequentBinds() {
        val sql = "SELECT :n, :other, :n"
        val repeated = KronosAtomicQueryTask(sql, mapOf("n" to 7, "other" to 19), targetType = typeOf<Int>())
        every { connection.prepareStatement("SELECT ?, ?, ?") } returns statement
        val seen = mutableListOf<Any?>()
        wrapper.config.arguments.register(KronosArgumentFactory { value, context ->
            if (seen.isEmpty()) {
                assertEquals(listOf<Any?>(7, 19, 7), context.params)
                (context.params as MutableList<Any?>)[1] = -1
            }
            seen.add(value)
            null
        })
        assertEquals(7, wrapper.first(repeated))
        assertEquals(listOf<Any?>(7, 19, 7), seen)
        verify(exactly = 1) { statement.setInt(2, 19) }
    }

    /**
     * The pool callback runs after the snapshot. A different thread edits
     * both retained settings objects during checkout. The current operation
     * keeps its original settings and the following one observes both edits.
     */
    @Test
    fun concurrentCheckoutEditsApplyOnTheNextQuery() {
        val settings = wrapper.config.statement
        val cursor = wrapper.config.resultSet
        val holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT
        every {
            connection.prepareStatement("SELECT ?", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, holdability)
        } returns statement
        assertEquals(7, wrapper.first(task))
        every { pool.connection } answers {
            CompletableFuture.runAsync {
                settings.fetchSize = 41
                cursor.holdability = holdability
            }.get(10, TimeUnit.SECONDS)
            connection
        }

        assertEquals(7, wrapper.first(task))
        assertEquals(7, wrapper.first(task))
        verify(exactly = 2) { statement.fetchSize = 17 }
        verify(exactly = 1) { statement.fetchSize = 41 }
        verify(exactly = 2) { connection.prepareStatement("SELECT ?") }
        verify(exactly = 1) {
            connection.prepareStatement("SELECT ?", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY, holdability)
        }
    }

    /**
     * A listener may retain or modify its operation settings. Change them on
     * every visit so accidental reuse leaks into the next assertion immediately.
     */
    private fun checkExtensionSettings(
        expected: Int,
        register: ((KronosStatementContext) -> Unit) -> Unit
    ) {
        assertEquals(7, wrapper.first(task))
        val seen = mutableListOf<KronosJdbcConfig>()
        register { context ->
            val local = context.config
            assertNotSame(wrapper.config, local)
            assertEquals(17, local.statement.fetchSize)
            local.statement.fetchSize = 99
            seen.add(local)
        }

        assertEquals(expected, wrapper.first(task))
        assertEquals(expected, wrapper.first(task))
        assertEquals(2, seen.size)
        assertNotSame(seen[0], seen[1])
        assertEquals(17, wrapper.config.statement.fetchSize)
    }

    @Test
    fun addedBinderSeesAnIndependentCopyOnEveryQuery() {
        checkExtensionSettings(7) { observe ->
            wrapper.config.arguments.register(KronosArgumentFactory { _, context ->
                observe(context)
                null
            })
        }
    }

    @Test
    fun addedPhysicalReaderSeesAnIndependentCopyOnEveryQuery() {
        checkExtensionSettings(13) { observe ->
            wrapper.config.columnMappers.register(KronosPhysicalValueReader { _, _, context ->
                observe(context)
                KronosPhysicalReadResult.Handled(13)
            })
        }
    }

    @Test
    fun addedVendorReaderSeesAnIndependentCopyOnEveryQuery() {
        checkExtensionSettings(23) { observe ->
            wrapper.config.columnMappers.registerVendorReader(KronosVendorValueReader { _, _, _, context ->
                observe(context)
                23
            })
        }
    }

    /**
     * Warning policy and SQL exception translation can change independently
     * while settings and binders remain identical. Check each transition.
     */
    @Test
    fun changingWarningPolicyAndTranslatorTakesEffectImmediately() {
        val warning = SQLWarning("notice")
        every { result.warnings } returns warning
        assertEquals(7, wrapper.first(task))
        wrapper.config.warningPolicy = KronosSqlWarningPolicy.THROW
        assertSame(warning, assertFailsWith<KronosSqlWarningException> { wrapper.first(task) }.cause)

        val translated = KronosJdbcException("custom")
        wrapper.config.exceptionTranslator = KronosSQLExceptionTranslator { _, _, _ -> translated }
        every { statement.executeQuery() } throws SQLException("driver failure")
        assertSame(translated, assertFailsWith<KronosJdbcException> { wrapper.first(task) })
    }
}
