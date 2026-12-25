package com.kotlinorm.orm.update

import com.kotlinorm.orm.select.where
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.testfixtures.cascade.onetoone.CarDetails
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.types.ToFilter
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun fallbackUsername(): String? = null

class UpdateClauseBehaviorTest : MysqlTestBase() {

    @Test
    fun invalidPatchNeverFallsBackToDefaultAssignments() {
        val clause = TestUser(1).update().by { it.id }
        assertFailsWith<IllegalArgumentException> { clause.patch("usrname" to "lost") }
        assertFailsWith<EmptyFieldsException> { clause.build() }
        assertFailsWith<EmptyFieldsException> { TestUser(1).update().patch() }
    }

    @Test
    fun rawConditionPatchBindsThePredicateWithoutAssigningTheKey() {
        val (sql, params) = TestUser(1).update().set { it.username = "new" }
            .where { "id = :id".asSql() }.patch("id" to 7).build()
        assertEquals("UPDATE `tb_user` SET `username` = :usernameNew, `update_time` = :updateTimeNew WHERE id = :id AND `deleted` = 0", sql)
        assertEquals(mapOf("id" to 7, "usernameNew" to "new"), params - "updateTimeNew")
    }

    /** Reject the whole patch before any assignment and keep direct execution guarded. */
    @Test
    fun invalidMixedPatchCannotExecuteAnEarlierPair() {
        val clause = TestUser(1).update().by { it.id }
        assertFailsWith<IllegalArgumentException> {
            clause.patch("username" to "not applied", "unknown" to 2)
        }
        assertFailsWith<EmptyFieldsException> { clause.execute(SamplePostgresJdbcWrapper()) }
        val task = clause.patch("score" to 9).build().atomicTasks.single()
        assertEquals(9, task.paramMap["scoreNew"])
        assertTrue("usernameNew" !in task.paramMap)
    }

    /** A named predicate alone must not make a patch a valid SET or recognize quoted literals. */
    @Test
    fun rawOnlyPatchDoesNotSynthesizeEntityAssignments() {
        val clause = TestUser(1).update().where { "id = :bound AND ':quoted' <> ''".asSql() }
        assertFailsWith<IllegalArgumentException> { clause.patch("quoted" to 5) }
        clause.patch("bound" to 9)
        assertFailsWith<EmptyFieldsException> { clause.build() }
    }

    /** SQL emits SET before WHERE even though Kotlin recorded the range first. */
    @Test
    fun rangeUpdatesKeepJdbcOrderAcrossConditionalAssignments() {
        fun plan(low: Int, high: Int, status: Int, assignUser: Boolean) =
            SubqueryOrder().where { it.status >= low && it.status < high }.update {
                it.status = status
                if (assignUser) it.userId = low
            }.cascade(false).build().atomicTasks.single()

        val first = plan(7, 16, 31, false)
        val second = plan(16, 7, 42, true)
        val third = plan(8, 20, 53, false)
        // Read backwards so a leaked binding from the last build is observable.
        assertEquals(listOf(53, 8, 20), third.parsed().jdbcParamList.toList())
        assertEquals(listOf(42, 16, 16, 7), second.parsed().jdbcParamList.toList())
        assertEquals(listOf(31, 7, 16), first.parsed().jdbcParamList.toList())
        assertTrue(first.sql.contains("SET `status` = "))
        assertTrue(first.sql.contains("WHERE `tb_subquery_order`.`status` >= "))
        assertTrue(first.sql.contains(" AND `tb_subquery_order`.`status` < "))
        assertTrue("`user_id`" !in first.sql)
        assertTrue("`user_id`" in second.sql)
        assertEquals(first.sql, third.sql)
    }

    /** Only an implicit update may use all entity fields when building its SET list. */
    @Test
    fun filteredAssignmentKeepsThePredicateAndOnlyItsDeclaredTarget() {
        val row = SubqueryOrder()
        val direct = row.update().where { it.id == 4 }.cascade(false)
        val filtered = row.where { it.id == 4 }.update { it.status = 9 }.cascade(false)

        // An explicit preview must leave the implicit clause and its metadata untouched.
        val first = filtered.build().atomicTasks.single()
        val full = direct.build().atomicTasks.single().statement as SqlDmlStatement.Update
        assertTrue(full.setPairs.any { it.columnName() == "user_id" })
        assertEquals(listOf("status"), (first.statement as SqlDmlStatement.Update).setPairs.map { it.columnName() })
        assertEquals(listOf(9, 4), first.parsed().jdbcParamList.toList())
        assertEquals(first.sql, filtered.build().atomicTasks.single().sql)
    }

    /** An omitted assignment cannot turn a filtered update into a full-entity write. */
    @Test
    fun skippedAssignmentRejectsEmptySet() {
        fun write(enabled: Boolean) = SubqueryOrder().where { it.id == 4 }.update {
            if (enabled) it.status = 5
        }
        write(true)
        assertFailsWith<IllegalArgumentException> { write(false) }
    }

    /** Increments share SQL structure, while every task owns the delta and the row key. */
    @Test
    fun repeatedIncrementsBindCurrentDelta() {
        fun increment(id: Int, amount: Int) = TestUser(id, "test").update()
            .set { it.gender += amount }.by { it.id }.build().atomicTasks.single()

        val first = increment(2, 5)
        val next = increment(3, 8)
        val firstUpdate = first.statement as SqlDmlStatement.Update
        val nextUpdate = next.statement as SqlDmlStatement.Update
        assertEquals(
            firstUpdate.setPairs.single { it.columnName() == "gender" },
            nextUpdate.setPairs.single { it.columnName() == "gender" }
        )
        assertEquals(5, first.paramMap["gender2PlusNew"])
        assertEquals(8, next.paramMap["gender2PlusNew"])
        assertEquals(3, next.paramMap["id"])
    }


    @Test
    fun missingFieldSelectorsCannotBroadenTheMutation() {
        val clause = CarDetails(id = 1).update()
        assertFailsWith<EmptyFieldsException> { clause.set(null) }
        assertFailsWith<EmptyFieldsException> { clause.by(null) }
        assertFailsWith<EmptyFieldsException> { clause.by { emptyList<Any?>() } }
        assertFailsWith<EmptyFieldsException> { clause.cascade(null) }
        assertFailsWith<EmptyFieldsException> { clause.cascade { emptyList<Any?>() } }
    }

    @Test
    fun explicitReferenceReenablesOnlyTheSelectedCascade() {
        val clause = CarDetails(id = 1).update().cascade(false).cascade { [CarDetails::car] }
        assertTrue(clause.context.cascadeEnabled)
        assertEquals("car", clause.context.cascadeAllowed?.single()?.name)
    }

    @Test
    fun `filtered writes reject a callback that supplies no SQL predicate`() {
        val noPredicate: ToFilter<TestUser, Boolean?> = { null }
        val rows = TestUser(1, "unchanged").where(noPredicate)
        assertFailsWith<IllegalArgumentException> { rows.update { it.username = "changed" } }
        assertFailsWith<IllegalArgumentException> { rows.delete() }
    }

    @Test
    fun `test build constructs Update syntax statement`() {
        val statement = TestUser(1, "test")
            .update()
            .set { it.username = "newName" }
            .by { it.id }
            .build()
            .singleStatement() as SqlDmlStatement.Update

        assertEquals("tb_user", statement.table.name)
        assertTrue(statement.setPairs.isNotEmpty(), "Update statement should have SET pairs")
        assertNotNull(statement.where, "Update statement should have WHERE clause")
    }

    @Test
    fun `default update binds the entity columns while strategies keep their ownership`() {
        val task = TestUser(id = 7, username = "neo", score = 12, gender = 1)
            .update()
            .build()

        val statement = task.singleStatement() as SqlDmlStatement.Update
        val assignedColumns = statement.setPairs.mapNotNull { it.columnName() }.toSet()

        // The default update still covers ordinary columns. Create-time and logical-delete
        // columns remain controlled by their strategies, while update-time remains generated.
        assertTrue(assignedColumns.containsAll(setOf("id", "username", "score", "gender")))
        assertTrue("create_time" !in assignedColumns)
        assertTrue("deleted" !in assignedColumns)
        assertTrue("update_time" in assignedColumns)
        assertEquals(12, task.atomicTasks.single().paramMap["scoreNew"])
    }

    @Test
    fun `test build includes SET clause assignments`() {
        val statement = TestUser(1, "test")
            .update()
            .set {
                it.username = "newName"
                it.gender = 1
            }
            .by { it.id }
            .build()
            .singleStatement() as SqlDmlStatement.Update

        assertTrue(statement.setPairs.size >= 2, "Should have at least 2 assignments")
        statement.setPairs.forEach { assignment ->
            assertTrue(assignment.target is SqlAssignmentTarget.Column)
            assertTrue(assignment.value is SqlExpr.Parameter)
            val parameter = (assignment.value as SqlExpr.Parameter).parameter
            assertTrue(parameter is SqlParameter.Named)
        }
    }

    @Test
    fun `test increment operation generates BinaryExpression with ADD`() {
        val statement = TestUser(1, "test")
            .update()
            .set {
                it.gender += 10
            }
            .by { it.id }
            .build()
            .singleStatement() as SqlDmlStatement.Update

        val genderAssignment = statement.setPairs.find { it.columnName() == "gender" }
        assertNotNull(genderAssignment, "Should have gender assignment")

        val binaryExpr = genderAssignment.value as? SqlExpr.Binary
        assertNotNull(binaryExpr, "Increment should generate SqlExpr.Binary")
        assertEquals(SqlBinaryOperator.Plus, binaryExpr.operator)
        assertTrue(binaryExpr.left is SqlExpr.Column)
        assertTrue(binaryExpr.right is SqlExpr.Parameter)
    }

    @Test
    fun `test decrement operation generates BinaryExpression with SUBTRACT`() {
        val statement = TestUser(1, "test")
            .update()
            .set {
                it.gender -= 5
            }
            .by { it.id }
            .build()
            .singleStatement() as SqlDmlStatement.Update

        val genderAssignment = statement.setPairs.find { it.columnName() == "gender" }
        assertNotNull(genderAssignment, "Should have gender assignment")

        val binaryExpr = genderAssignment.value as? SqlExpr.Binary
        assertNotNull(binaryExpr, "Decrement should generate SqlExpr.Binary")
        assertEquals(SqlBinaryOperator.Minus, binaryExpr.operator)
        assertTrue(binaryExpr.left is SqlExpr.Column)
        assertTrue(binaryExpr.right is SqlExpr.Parameter)
    }

    @Test
    fun `test WHERE clause is syntax expression`() {
        val statement = TestUser(1, "test")
            .update()
            .set { it.username = "newName" }
            .where { it.id == 1 && it.username == "test" }
            .build()
            .singleStatement() as SqlDmlStatement.Update

        val where = assertNotNull(statement.where, "Update statement should have WHERE clause")
        assertTrue(where is SqlExpr.Binary)
        assertEquals(SqlBinaryOperator.And, where.operator)
    }

    @Test
    fun `runtime table override requalifies update where columns`() {
        val task = TestUser(1, "test")
            .apply { __tableName += "_001" }
            .update()
            .set { it.username = "newName" }
            .where { it.id == 1 }
            .build(SamplePostgresJdbcWrapper())
            .atomicTasks
            .single()

        assertEquals(
            """UPDATE "tb_user_001" SET "username" = :usernameNew, "update_time" = :updateTimeNew WHERE "tb_user_001"."id" = :id AND "deleted" = FALSE""",
            task.sql
        )
        assertEquals(
            mapOf("usernameNew" to "newName", "id" to 1),
            task.paramMap.filterKeys { it != "updateTimeNew" }
        )
        assertNotNull(task.paramMap["updateTimeNew"])
    }

    @Test
    fun `set assignment accepts elvis value expression`() {
        val task = TestUser(1, "test")
            .update()
            .set { it.username = fallbackUsername() ?: "anonymous" }
            .by { it.id }
            .build()

        assertEquals("anonymous", task.atomicTasks.single().paramMap["usernameNew"])
    }

    private fun com.kotlinorm.beans.task.KronosActionTask.singleStatement() =
        atomicTasks.single().statement

    private fun com.kotlinorm.syntax.statement.SqlUpdateSetPair.columnName(): String? =
        (target as? SqlAssignmentTarget.Column)?.identifier?.last
}
