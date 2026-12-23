package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.ActionEvent
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.handleLogResult
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class GeneratedKeyResultTest : MysqlTestBase() {
    @Test
    fun withIdAddsGeneratedKeyFieldOnlyForDatabaseGeneratedIdentity() {
        val generatedTask = TestUser(username = "alpha")
            .insert()
            .withId()
            .build()
            .component3()
            .single()
        val assignedTask = TestUser(id = 1, username = "beta")
            .insert()
            .withId()
            .build()
            .component3()
            .single()
        val plainTask = TestUser(username = "gamma")
            .insert()
            .build()
            .component3()
            .single()

        assertEquals(identityField(), generatedTask.generatedKeyField)
        assertEquals(null, assignedTask.generatedKeyField)
        assertEquals(null, plainTask.generatedKeyField)
    }

    @Test
    fun executeQueriesGeneratedKeyFallbackOnlyForRequestedInsertTasks() {
        val wrapper = GeneratedKeyRecordingWrapper(fallbackResult = 99L)
        val requestedInsert = KronosAtomicActionTask(
            sql = "INSERT INTO user(name) VALUES(:name)",
            paramMap = mapOf("name" to "alpha"),
            operationType = KOperationType.INSERT,
            statement = generatedKeyInsert(),
            generatedKeyField = identityField()
        )
        val plainInsert = KronosAtomicActionTask(
            sql = "INSERT INTO user(name) VALUES(:name)",
            paramMap = mapOf("name" to "beta"),
            operationType = KOperationType.INSERT
        )
        val requestedUpdate = KronosAtomicActionTask(
            sql = "UPDATE user SET name = :name",
            paramMap = mapOf("name" to "gamma"),
            operationType = KOperationType.UPDATE,
            generatedKeyField = identityField()
        )

        val requestedResult = requestedInsert.execute(wrapper)
        val plainResult = plainInsert.execute(wrapper)
        val updateResult = requestedUpdate.execute(wrapper)

        assertEquals(99L, requestedInsert.lastInsertId)
        assertEquals(99L, requestedResult.lastInsertId)
        assertEquals(emptyMap(), requestedResult.stash)
        assertEquals(null, plainResult.lastInsertId)
        assertEquals(null, updateResult.lastInsertId)
        assertEquals(listOf("SELECT LAST_INSERT_ID()"), wrapper.querySql)
    }

    @Test
    fun executeUsesWrapperGeneratedKeyWithoutFallbackQuery() {
        val wrapper = GeneratedKeyRecordingWrapper(generatedKeyFromUpdate = 303L, fallbackResult = 99L)
        val task = KronosAtomicActionTask(
            sql = "INSERT INTO user(name) VALUES(:name)",
            paramMap = mapOf("name" to "alpha"),
            operationType = KOperationType.INSERT,
            statement = generatedKeyInsert(),
            generatedKeyField = identityField()
        )

        val result = task.execute(wrapper)

        assertContentEquals(listOf<Any?>(303L), task.generatedKeys)
        assertEquals(303L, task.lastInsertId)
        assertEquals(303L, result.lastInsertId)
        assertEquals(emptyList(), wrapper.querySql)
    }

    @Test
    fun executeSkipsUnsafeGeneratedKeyFallbackForDM8() {
        val wrapper = GeneratedKeyRecordingWrapper(databaseType = DBType.DM8, fallbackResult = 404L)
        val task = KronosAtomicActionTask(
            sql = "INSERT INTO user(name) VALUES(:name)",
            paramMap = mapOf("name" to "alpha"),
            operationType = KOperationType.INSERT,
            statement = generatedKeyInsert(),
            generatedKeyField = identityField()
        )

        val result = task.execute(wrapper)

        assertEquals(null, result.lastInsertId)
        assertEquals(emptyList(), wrapper.querySql)
    }

    @Test
    fun executeSkipsFallbackWhenH2HasNoSafeGeneratedKeyQuery() {
        val wrapper = GeneratedKeyRecordingWrapper(databaseType = DBType.H2, fallbackResult = 404L)
        val task = KronosAtomicActionTask(
            sql = "INSERT INTO user(name) VALUES(:name)",
            paramMap = mapOf("name" to "alpha"),
            operationType = KOperationType.INSERT,
            statement = generatedKeyInsert(),
            generatedKeyField = identityField()
        )

        val result = task.execute(wrapper)

        assertEquals(null, result.lastInsertId)
        assertEquals(emptyList(), wrapper.querySql)
    }

    @Test
    fun afterActionAndAfterExecuteCanReadGeneratedKeyProperty() {
        val wrapper = GeneratedKeyRecordingWrapper(fallbackResult = 202L)
        val task = KronosAtomicActionTask(
            sql = "INSERT INTO user(name) VALUES(:name)",
            paramMap = mapOf("name" to "alpha"),
            operationType = KOperationType.INSERT,
            statement = generatedKeyInsert(),
            generatedKeyField = identityField()
        )
        val oldAfterEvents = ActionEvent.afterActionEvents.toList()
        var eventObservedLastInsertId: Long? = null
        var afterExecuteObservedLastInsertId: Long? = null
        ActionEvent.afterActionEvents.clear()
        ActionEvent.afterActionEvents += { actionTask, _ -> eventObservedLastInsertId = actionTask.lastInsertId }

        try {
            val result = task.toKronosActionTask()
                .doAfterExecute { afterExecuteObservedLastInsertId = lastInsertId }
                .execute(wrapper)

            assertEquals(202L, eventObservedLastInsertId)
            assertEquals(202L, afterExecuteObservedLastInsertId)
            assertEquals(202L, result.lastInsertId)
            assertEquals(listOf("SELECT LAST_INSERT_ID()"), wrapper.querySql)
        } finally {
            ActionEvent.afterActionEvents.clear()
            ActionEvent.afterActionEvents.addAll(oldAfterEvents)
        }
    }

    /**
     * An immediate insert must keep the same event order, fallback identity read and
     * aggregate isolation as an explicitly built action. The result seen by a logger
     * may be retained and mutated after the operation returns.
     */
    @Test
    fun directAndBuiltInsertsKeepTheSameEventsAndKeyFallback() {
        val previousBefore = ActionEvent.beforeActionEvents.toList()
        val previousAfter = ActionEvent.afterActionEvents.toList()
        val previousLog = handleLogResult
        val events = mutableListOf<String>()
        val logged = mutableListOf<KronosOperationResult>()
        try {
            // Observe the key only after the fallback query and stash a per-action value.
            ActionEvent.beforeActionEvents.clear()
            ActionEvent.afterActionEvents.clear()
            ActionEvent.beforeActionEvents += { task, _ ->
                events += "before"
                task.stash["hook"] = "captured"
            }
            ActionEvent.afterActionEvents += { task, _ -> events += "after:${task.lastInsertId}" }
            handleLogResult = { _, result, _ ->
                events += "log"
                logged += result as KronosOperationResult
            }
            for (direct in listOf(true, false)) {
                val wrapper = GeneratedKeyRecordingWrapper(fallbackResult = 97L)
                val insert = TestUser(username = "alpha").insert().cascade(false).withId()
                val result = if (direct) insert.execute(wrapper) else insert.build(wrapper).execute(wrapper)
                assertEquals(listOf("before", "after:97", "log"), events)
                assertEquals(listOf("SELECT LAST_INSERT_ID()"), wrapper.querySql)
                assertEquals(KronosOperationResult(1, 97L), result)
                // Mutating retained logging output must not change caller-visible data.
                assertNotSame(result, logged.single())
                logged.single().stash.clear()
                assertEquals("captured", result.stash["hook"])
                events.clear()
                logged.clear()
            }
        } finally {
            ActionEvent.beforeActionEvents.clear()
            ActionEvent.beforeActionEvents.addAll(previousBefore)
            ActionEvent.afterActionEvents.clear()
            ActionEvent.afterActionEvents.addAll(previousAfter)
            handleLogResult = previousLog
        }
    }

    /**
     * A wrapper may invoke its transactional block more than once. Both execution
     * paths must reuse the same prepared task on retry, propagate the original
     * failure on exhaustion, and create a fresh task for the next execution.
     */
    @Test
    fun directAndBuiltInsertsDelegateRetryAndFailureToTheWrapper() {
        for (direct in listOf(true, false)) {
            val wrapper = RetryInsertWrapper()
            val clause = TestUser(id = 2).insert().cascade(false)
            fun runInsert() = if (direct) clause.execute(wrapper) else clause.build(wrapper).execute(wrapper)

            // Force both attempts to fail, then allow the next operation to succeed.
            assertSame(wrapper.failure, assertFailsWith<IllegalStateException> { runInsert() })
            assertEquals(1, wrapper.transactions)
            assertEquals(2, wrapper.attempts.size)
            assertSame(wrapper.attempts.first(), wrapper.attempts.last())
            assertEquals(1, runInsert().affectedRows)
            assertEquals(2, wrapper.transactions)
            assertEquals(3, wrapper.attempts.size)
            assertNotSame(wrapper.attempts.first(), wrapper.attempts.last())
        }
    }

    private class RetryInsertWrapper : SampleMysqlJdbcWrapper() {
        val failure = IllegalStateException("retryable")
        val attempts = mutableListOf<KAtomicActionTask>()
        var transactions = 0

        /** Retry the controlled failure once, without swallowing any unrelated exception. */
        override fun transact(
            isolation: TransactionIsolation?,
            timeout: Int?,
            block: TransactionScope.() -> Any?
        ): Any? {
            transactions++
            // Re-enter the same transactional block exactly once on the injected failure.
            return try {
                TransactionScope().block()
            } catch (error: IllegalStateException) {
                if (error !== failure) throw error
                TransactionScope().block()
            }
        }

        override fun update(task: KAtomicActionTask): Int {
            attempts += task
            if (attempts.size <= 2) throw failure
            return 1
        }
    }

    private fun identityField(): Field = Field(
        columnName = "id",
        primaryKey = PrimaryKeyType.IDENTITY,
        tableName = "tb_user"
    )

    private fun generatedKeyInsert(): SqlDmlStatement.Insert = SqlDmlStatement.Insert(
        table = SqlTable.Ident("tb_user"),
        columns = listOf(SqlIdentifier.of("name")),
        mode = SqlInsertMode.Values(
            listOf(listOf(SqlExpr.Parameter(SqlParameter.Named("name"))))
        )
    )

    private class GeneratedKeyRecordingWrapper(
        private val databaseType: DBType = DBType.Mysql,
        private val generatedKeyFromUpdate: Long? = null,
        private val fallbackResult: Any? = null
    ) : KronosDataSourceWrapper {
        val querySql = mutableListOf<String>()
        override val url: String = "jdbc:mysql://localhost:3306/kronos"
        override val userName: String = "kronos"
        override val dbType: DBType = databaseType

        override fun toList(task: KAtomicQueryTask): List<Any?> = emptyList()

        override fun first(task: KAtomicQueryTask): Any? {
            querySql += task.sql
            return fallbackResult
        }

        override fun update(task: KAtomicActionTask): Int {
            generatedKeyFromUpdate?.let {
                task.generatedKeys += it
                task.lastInsertId = it
            }
            return 1
        }

        override fun batchUpdate(task: KronosAtomicBatchTask): IntArray = intArrayOf(1)

        override fun transact(
            isolation: TransactionIsolation?,
            timeout: Int?,
            block: TransactionScope.() -> Any?
        ): Any? = TransactionScope().block()
    }
}
