package com.kotlinorm.orm.delete

import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.testfixtures.cascade.onetoone.CarDetails
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DeleteClauseBehaviorTest : MysqlTestBase() {

    private val user by lazy { TestUser(1) }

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
