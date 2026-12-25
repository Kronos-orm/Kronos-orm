package com.kotlinorm.orm.delete

import com.kotlinorm.Kronos
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.update.update
import com.kotlinorm.orm.upsert.upsert
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.testfixtures.cascade.onetoone.CarDetails
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import com.kotlinorm.orm.select.where
import kotlin.test.assertSame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DeleteClauseBehaviorTest : MysqlTestBase() {

    /** Range endpoints belong to the execution, even if both physical and logical plans are shared. */
    @Test
    fun repeatedRangesRebindParametersAndSeparateDeleteModes() {
        val wrapper = SamplePostgresJdbcWrapper()
        fun range(low: Int, high: Int, logical: Boolean) =
            TestUser().where { it.id >= low && it.id < high }
                .delete().logic(logical).cascade(false).build(wrapper).atomicTasks.single()

        val physical = range(4, 8, false)
        val logical = range(9, 12, true)
        val nextPhysical = range(8, 4, false)
        val nextLogical = range(12, 9, true)

        // Both modes use the same table and predicate, but have different statements and guards.
        assertTrue(physical.statement is SqlDmlStatement.Delete)
        assertTrue(logical.statement is SqlDmlStatement.Update)
        assertSame(physical.statement, nextPhysical.statement)
        assertSame(logical.statement, nextLogical.statement)
        // Logical deletes bind strategy fields before the two WHERE endpoints.
        assertEquals(listOf(12, 9), nextLogical.parsed().jdbcParamList.toList().takeLast(2))
        assertEquals(listOf(8, 4), nextPhysical.parsed().jdbcParamList.toList())
        assertEquals(listOf(9, 12), logical.parsed().jdbcParamList.toList().takeLast(2))
        assertEquals(listOf(4, 8), physical.parsed().jdbcParamList.toList())
    }

    /**
     * Policy selection belongs to each build, even if one clause is reused.
     * The physical preview must contain only the two original range parameters.
     */
    @Test
    fun changingModeOnOneRangeDoesNotLeakStrategyValues() {
        val wrapper = SamplePostgresJdbcWrapper()
        val lower = 3
        val upper = 42
        val clause = TestUser().where { it.id >= lower && it.id < upper }.delete().cascade(false)
        val logical = clause.logic().build(wrapper).atomicTasks.single()
        val physical = clause.logic(false).build(wrapper).atomicTasks.single()
        val restored = clause.logic().build(wrapper).atomicTasks.single()
        assertTrue(logical.statement is SqlDmlStatement.Update)
        assertTrue(physical.statement is SqlDmlStatement.Delete)
        assertEquals(listOf(lower, upper), physical.parsed().jdbcParamList.toList())
        assertEquals(2, physical.paramMap.size)
        assertEquals(logical.sql, restored.sql)
        assertEquals(listOf(lower, upper), restored.parsed().jdbcParamList.toList().takeLast(2))
    }

    private val user by lazy { TestUser(1) }

    /**
     * Both physical and logical deletes still use one transaction per operation when
     * they execute directly. Hooks attached to an explicit build remain independent
     * of this shortcut and observe the same result metadata.
     */
    @Test
    fun immediateDeletesKeepTransactionAndResultMetadata() {
        val wrapper = RecordingDeleteWrapper()
        val clause = user.delete().cascade(false).by { it.id }
        val physical = clause.logic(false).execute(wrapper)
        assertEquals(3, physical.affectedRows)
        assertEquals(1, physical.stash["attempt"])
        assertTrue(wrapper.tasks.single().statement is SqlDmlStatement.Delete)

        // The logical mutation emits UPDATE SQL but remains a DELETE for events and logging.
        val logical = clause.logic(true).execute(wrapper)
        assertEquals(2, logical.stash["attempt"])
        assertTrue(wrapper.tasks.last().statement is SqlDmlStatement.Update)
        assertTrue(wrapper.tasks.all { it.operationType == KOperationType.DELETE })
        val built = clause.build(wrapper).doAfterExecute { stash["hook"] = true }.execute(wrapper)
        assertEquals(true, built.stash["hook"])
        assertEquals(3, wrapper.transactions)
    }

    /** A no-match DELETE commits once. An exception must escape through the same boundary. */
    @Test
    fun rangeDeletePreservesZeroRowsAndPropagatesFailure() {
        val wrapper = RecordingDeleteWrapper()
        val clause = TestUser().where { it.id >= 9 && it.id < 4 }
            .delete().logic(false).cascade(false)
        wrapper.rows = 0
        assertEquals(0, clause.execute(wrapper).affectedRows)
        assertEquals(1, wrapper.commits)
        wrapper.failure = IllegalStateException("range delete failed")
        val failure = assertFailsWith<IllegalStateException> { clause.execute(wrapper) }
        assertSame(wrapper.failure, failure)
        assertEquals(1, wrapper.commits)
        assertEquals(1, wrapper.rollbacks)
        assertEquals(2, wrapper.transactions)
    }

    /**
     * The default provider is dynamic. It must be consulted again for a new terminal
     * operation, but never between rendering the parent SQL and starting its transaction.
     */
    @Test
    fun directWritesUseOneTenantPerTerminalOperation() {
        val saved = Kronos.dataSource
        val first = RecordingDeleteWrapper()
        val second = RecordingDeleteWrapper()
        var routes = 0
        try {
            // SET captures a plan immediately. Terminal routing starts after capture.
            Kronos.dataSource = first
            val query = SubqueryOrder().select { it.status }.where { it.id == 3 }.take(1)
            val update = SubqueryOrder(id = 7).update().patch("status" to query).by { it.id }.cascade(false)
            Kronos.dataSource = { if (++routes % 2 == 1) first else second }
            update.execute(null)
            TestUser(7).delete().logic(false).by { it.id }.cascade(false).execute(null)
            SubqueryOrder(9, 1, 2).upsert { it.status }.onConflict().execute(null)
            update.execute(null)
            assertEquals(4, routes)
            assertEquals(listOf(KOperationType.UPDATE, KOperationType.UPSERT), first.tasks.map { it.operationType })
            assertEquals(listOf(KOperationType.DELETE, KOperationType.UPDATE), second.tasks.map { it.operationType })
            assertEquals(2, first.transactions)
            assertEquals(2, second.transactions)
            // An explicit connector bypasses the provider and reuses the captured plan.
            val task = update.build(first).atomicTasks.single()
            assertEquals(listOf(3, 7), task.parsed().jdbcParamList.toList())
            assertEquals(4, routes)
        } finally {
            Kronos.dataSource = saved
        }
    }

    private class RecordingDeleteWrapper : SamplePostgresJdbcWrapper() {
        var transactions = 0
        var commits = 0
        var rollbacks = 0
        var rows = 3
        var failure: IllegalStateException? = null
        val tasks = mutableListOf<KAtomicActionTask>()

        override fun <T> transact(
            isolation: TransactionIsolation?,
            timeout: Int?,
            block: TransactionScope.() -> T
        ): T {
            transactions++
            return try {
                TransactionScope().block().also { commits++ }
            } catch (error: Throwable) {
                rollbacks++
                throw error
            }
        }

        override fun update(task: KAtomicActionTask): Int {
            tasks.add(task)
            task.stash["attempt"] = transactions
            failure?.let { throw it }
            return rows
        }
    }

    @Test
    fun logicalDeleteIncrementsVersionAndHonorsTheExistingIdFilter() {
        val row = CarDetails(id = 9, version = 2, deleted = false)
        val task = row.delete().cascade(false).by { it.id }.where().build().atomicTasks.single()
        val update = task.statement as SqlDmlStatement.Update
        assertEquals(9, task.paramMap["id"])
        assertTrue(task.paramMap.containsKey("version2PlusNew"), task.sql)
        assertTrue(update.setPairs.any { it.value is SqlExpr.Binary })
        assertNotNull(update.where)
        assertEquals(2, row.version)
    }

    @Test
    fun missingFieldSelectorsCannotBroadenTheMutation() {
        val clause = CarDetails(id = 1).delete()
        assertFailsWith<EmptyFieldsException> { clause.by(null) }
        assertFailsWith<EmptyFieldsException> { clause.by { emptyList<Any?>() } }
        assertFailsWith<EmptyFieldsException> { clause.cascade(null) }
        assertFailsWith<EmptyFieldsException> { clause.cascade { emptyList<Any?>() } }
    }

    @Test
    fun explicitReferenceReenablesOnlyTheSelectedCascade() {
        val clause = CarDetails(id = 1).delete().cascade(false).cascade { [CarDetails::car] }
        assertTrue(clause.context.cascadeEnabled)
        assertEquals("car", clause.context.cascadeAllowed?.single()?.name)
    }

    @Test
    fun testBuildPhysicalDeleteStatementBasic() {
        val statement = user.delete()
            .logic(false)
            .by { it.id }
            .build()
            .singleStatement() as SqlDmlStatement.Delete

        assertEquals("tb_user", statement.table.name)
        assertNotNull(statement.where)
    }

    @Test
    fun testBuildPhysicalDeleteStatementWithWhere() {
        val statement = user.delete()
            .logic(false)
            .where {
                it.id > 10 && it.id < 100
            }
            .build()
            .singleStatement() as SqlDmlStatement.Delete

        assertNotNull(statement.where)
    }

    @Test
    fun testBuildLogicDeleteStatement() {
        val statement = user.delete()
            .where {
                it.id.eq
            }
            .build()
            .singleStatement() as SqlDmlStatement.Update

        assertEquals("tb_user", statement.table.name)
        assertTrue(statement.setPairs.isNotEmpty())
        assertNotNull(statement.where)
    }

    @Test
    fun `runtime table override requalifies delete where columns`() {
        val task = TestUser(1)
            .apply { __tableName += "_001" }
            .delete()
            .logic(false)
            .where { it.id == 1 }
            .build(SamplePostgresJdbcWrapper())
            .atomicTasks
            .single()

        assertEquals(
            """DELETE FROM "tb_user_001" WHERE "tb_user_001"."id" = :id""",
            task.sql
        )
        assertEquals(mapOf("id" to 1), task.paramMap)
    }

    private fun com.kotlinorm.beans.task.KronosActionTask.singleStatement() =
        atomicTasks.single().statement
}
