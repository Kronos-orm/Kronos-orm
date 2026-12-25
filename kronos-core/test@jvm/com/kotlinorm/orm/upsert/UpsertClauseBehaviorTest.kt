/**
 * Copyright 2022-2026 kronos-orm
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

package com.kotlinorm.orm.upsert

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.CreateTime
import com.kotlinorm.annotations.LogicDelete
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.TableIndex
import com.kotlinorm.annotations.UpdateTime
import com.kotlinorm.annotations.Version
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.generator.customIdGenerator
import com.kotlinorm.testfixtures.cascade.onetoone.CarDetails
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.orm.update.update
import java.sql.Types
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KIdGenerator
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlConflictTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.syntax.statement.SqlUpsertAction
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UpsertClauseBehaviorTest : MysqlTestBase() {

    /** A batched probe without explicit on fields must use each row's own primary key. */
    @Test
    fun batchProbeInfersEachRowsPrimaryKey() {
        val wrapper = UpsertMatchWrapper(rowExists = true)
        val tasks = listOf(9, 10).map { id ->
            UpsertBehaviorUser(id, "row-$id").upsert { it.name }.cascade(false).build(wrapper)
        }
        val merged = tasks.merge()
        merged.execute(wrapper)
        assertEquals(listOf(9, 10), wrapper.queries.map { it.params["id"] })
        assertTrue(wrapper.queries.all { "WHERE `id` = :id" in it.sql })
        assertEquals(listOf(9, 10), merged.atomicTasks.map { it.paramMap["id"] })
        assertTrue(merged.atomicTasks.all { "WHERE `id` = :id" in it.sql })
    }

    /** A unique index can stand in for an absent identity only when all components are known. */
    @Test
    fun implicitProbeRequiresCompleteCompositeKey() {
        val wrapper = UpsertMatchWrapper(rowExists = true)
        val partial = UpsertTenantUser(tenantId = 7, name = "missing email")
        assertFailsWith<IllegalArgumentException> { partial.upsert { it.name }.build(wrapper) }
        assertTrue(wrapper.shapes().isEmpty())

        val complete = UpsertTenantUser(tenantId = 7, email = "a@example.com", name = "after")
        complete.upsert { it.name }.cascade(false).execute(wrapper)
        val predicate = "WHERE `tenant_id` = :tenantId AND `email` = :email"
        assertTrue(predicate in wrapper.queries.single().sql)
        assertTrue(predicate in wrapper.actions.single().sql)
    }

    /** Never issue a probe that could lead to an unfiltered fallback UPDATE. */
    @Test
    fun missingProbeTargetCannotUpdateAllRows() {
        val wrapper = UpsertMatchWrapper(rowExists = true)
        assertFailsWith<IllegalArgumentException> {
            UpsertBehaviorUser(name = "no-key").upsert().execute(wrapper)
        }
        assertTrue(wrapper.shapes().isEmpty())
    }

    /** Deferring the match probe must not make a previously built update see a later patch. */
    @Test
    fun deferredProbeRetainsItsOriginalAssignments() {
        val wrapper = UpsertMatchWrapper(rowExists = true)
        val clause = UpsertBehaviorUser(id = 2).upsert { it.name }.on { it.id }.cascade(false)
        val first = clause.patch("name" to "first").build(wrapper)
        val second = clause.patch("name" to "second").build(wrapper)
        second.execute(wrapper)
        first.execute(wrapper)
        assertEquals(listOf("second", "first"), wrapper.actions.map { it.params["nameNew"] })
        assertEquals(listOf(2, 2), wrapper.queries.map { it.params["id"] })
    }

    /** The incoming row and the nullable conflict RHS use separate JDBC placeholders. */
    @Test
    fun capturedConflictValueNeverReplacesInsertValue() {
        fun task(id: Int, replacement: String?) = UpsertBehaviorUser(id, "seed", 5)
            .upsert().onConflict { it.id }.update { current, _ -> current.name = replacement }
            .build().atomicTasks.single()

        val first = task(7, "after")
        val second = task(9, null)
        assertEquals(listOf(9, "seed", 5, null), second.parsed().jdbcParamList.toList())
        assertEquals(listOf(7, "seed", 5, "after"), first.parsed().jdbcParamList.toList())
        val nullable = second.paramMap.entries.single { it.value == null }.key
        assertEquals(Types.VARCHAR, JdbcParameterTypeHints.from(second.stash)[nullable])
        assertEquals("seed", second.paramMap["name"])
    }

    /** A lock request and creation-time filtering belong only to this statement. */
    @Test
    fun conflictPoliciesLeaveCachedEntityMetadataIntact() {
        val row = UpsertStrategyUser(id = 15, name = "original")
        val clause = row.upsert().lock().onConflict()
        val original = clause.allFields.map { it.name }
        val first = clause.build().atomicTasks.single()
        val second = clause.build().atomicTasks.single()
        assertEquals(first.sql, second.sql)
        assertEquals(original, clause.allFields.map { it.name })
        assertTrue("createdAt" in original)
        val independent = UpsertStrategyUser(id = 17).update().context
        assertTrue(independent.optimisticLockStrategy?.enabled == true)
        assertTrue(independent.allFields.any { it.name == "createdAt" })
    }

    /** A shared insert and conflict layout must never carry the previous row's values. */
    @Test
    fun repeatedUpsertsRebindInsertAndConflictParameters() {
        fun plan(id: Int, name: String) = UpsertBehaviorUser(id, name, 2)
            .upsert { it.name }.onConflict().build().atomicTasks.single()

        val first = plan(2, "before")
        val next = plan(3, "after")
        val firstStatement = first.statement as SqlDmlStatement.Upsert
        val nextStatement = next.statement as SqlDmlStatement.Upsert
        assertEquals(firstStatement.values, nextStatement.values)
        assertEquals(firstStatement.action, nextStatement.action)
        assertEquals("before", first.paramMap["name"])
        assertEquals("after", next.paramMap["name"])
        assertEquals(3, next.paramMap["id"])
    }


    @Test
    fun incompleteCompositeUniqueKeyCannotBecomeAConflictTarget() {
        val row = UpsertTenantUser(tenantId = 7, name = "missing email")
        val error = assertFailsWith<IllegalArgumentException> {
            row.upsert { it.name }.onConflict().build()
        }
        assertTrue(error.message.orEmpty().contains("Unable to infer upsert conflict target"))
    }

    @Test
    fun conflictUpdateRequiresConflictModeBeforeInvokingTheCallback() {
        val row = UpsertBehaviorUser(id = 7, name = "original")
        val error = assertFailsWith<IllegalArgumentException> {
            row.upsert().update { current, incoming -> current.name = incoming.name }
        }
        assertTrue(error.message.orEmpty().contains("onConflict"))
        assertEquals("original", row.name)
    }

    /**
     * A mutable set callback invokes the Kotlin setter and records its value for SQL.
     * The probe and subsequent update must never evaluate the right-hand side again.
     */
    @Test
    fun explicitSetSuppliesTheUpdateValueWhenTheProbeMatches() {
        val wrapper = UpsertMatchWrapper(rowExists = true)
        val row = UpsertBehaviorUser(id = 9, name = "before")
        val names = mutableListOf("after", "unused")
        val clause = row.upsert().on { it.id }.set { it.name = names.removeAt(0) }
        assertEquals("after", row.name)

        // Both consumers must see the same value even after the database probe.
        clause.execute(wrapper)
        assertEquals(mapOf("id" to 9, "nameNew" to "after"), wrapper.actions.single().params)
        assertEquals(listOf("unused"), names.toList())
    }

    /** Unlike set, a conflict update records SQL without mutating the inserted entity. */
    @Test
    fun conflictUpdateKeepsTheOriginalInsertValue() {
        val row = UpsertBehaviorUser(id = 9, name = "before")
        val task = row.upsert().onConflict { it.id }.update { current, _ ->
            current.name = "after"
        }.build()
        assertEquals("before", row.name)
        assertEquals("before", task.atomicTasks.single().paramMap["name"])
    }

    @Test
    fun nullSelectorAndEmptyCascadeFailBeforeTheProbe() {
        val clause = UpsertBehaviorUser(id = 7).upsert()
        assertFailsWith<EmptyFieldsException> { clause.on(null) }
        assertFailsWith<EmptyFieldsException> { clause.cascade { emptyList<Any?>() } }
    }

    @Test
    fun `on conflict build exposes complete syntax upsert statement`() {
        val task = UpsertBehaviorUser(id = 7, name = "seed", count = 2)
            .upsert { it.name }
            .patch(
                "count" to SqlExpr.NumberLiteral("10"),
                "name" to KronosFunctionExpr(SqlExpr.StringLiteral("patched"), "literal")
            )
            .onConflict()
            .build()

        assertEquals(
            SqlDmlStatement.Upsert(
                table = SqlTable.Ident("upsert_behavior_user"),
                columns = listOf(SqlIdentifier.of("id"), SqlIdentifier.of("name"), SqlIdentifier.of("count")),
                values = listOf(
                    SqlExpr.Parameter(SqlParameter.Named("id")),
                    SqlExpr.Parameter(SqlParameter.Named("name")),
                    SqlExpr.Parameter(SqlParameter.Named("count"))
                ),
                primaryKeys = listOf(SqlIdentifier.of("id")),
                conflictTarget = SqlConflictTarget(columns = listOf(SqlIdentifier.of("id"))),
                action = SqlUpsertAction.Update(
                    listOf(
                        SqlUpdateSetPair(
                            SqlAssignmentTarget.Column(SqlIdentifier.of("name")),
                            SqlExpr.StringLiteral("patched")
                        ),
                        SqlUpdateSetPair(
                            SqlAssignmentTarget.Column(SqlIdentifier.of("count")),
                            SqlExpr.NumberLiteral("10")
                        )
                    )
                )
            ),
            task.atomicTasks.single().statement
        )
        assertEquals(
            mapOf("id" to 7, "name" to "seed", "count" to 2),
            task.atomicTasks.single().paramMap
        )
    }

    @Test
    fun `on conflict assignment can reuse another field expression`() {
        val countField = UpsertBehaviorUser().__columns.single { it.name == "count" }
        val task = UpsertBehaviorUser(id = 8, name = "seed", count = 5)
            .upsert { it.name }
            .patch("name" to countField)
            .onConflict()
            .build()

        assertEquals(
            SqlUpsertAction.Update(
                listOf(
                    SqlUpdateSetPair(
                        SqlAssignmentTarget.Column(SqlIdentifier.of("name")),
                        SqlExpr.Column(tableName = "upsert_behavior_user", columnName = "count")
                    )
                )
            ),
            (task.atomicTasks.single().statement as SqlDmlStatement.Upsert).action
        )
        assertEquals(mapOf("id" to 8, "name" to "seed", "count" to 5), task.atomicTasks.single().paramMap)
    }

    @Test
    fun `on conflict explicit target overrides primary key target`() {
        val task = UpsertBehaviorUser(id = 9, name = "business-key", count = 6)
            .upsert { it.count }
            .on { it.name }
            .onConflict()
            .build()

        val statement = task.atomicTasks.single().statement as SqlDmlStatement.Upsert
        assertEquals(listOf(SqlIdentifier.of("name")), statement.primaryKeys)
        assertEquals(SqlConflictTarget(columns = listOf(SqlIdentifier.of("name"))), statement.conflictTarget)
    }

    @Test
    fun `on conflict infers global primary key strategy target when model has no primary annotation`() {
        val previousStrategy = Kronos.primaryKeyStrategy
        Kronos.primaryKeyStrategy = KronosCommonStrategy(
            enabled = true,
            field = Field("code", "code", primaryKey = PrimaryKeyType.DEFAULT)
        )

        try {
            val pojo = UpsertGlobalKeyUser(code = "A-100", name = "Desk")
            val task = pojo
                .upsert { it.name }
                .onConflict()
                .build()

            val statement = task.atomicTasks.single().statement as SqlDmlStatement.Upsert
            assertEquals(listOf(SqlIdentifier.of("code")), statement.primaryKeys)
            assertEquals(SqlConflictTarget(columns = listOf(SqlIdentifier.of("code"))), statement.conflictTarget)
        } finally {
            Kronos.primaryKeyStrategy = previousStrategy
        }
    }

    @Test
    fun `on conflict infers single unique index target when primary key value is absent`() {
        val pojo = UpsertUniqueUser(email = "ada@example.com", name = "Ada")
        val task = pojo
            .upsert { it.name }
            .onConflict()
            .build()

        val columnByName = pojo.__columns.associateBy { it.columnName }
        assertEquals(listOf("email"), pojo.__tableIndexes.single().columns.toList())
        assertEquals(listOf("email"), pojo.__tableIndexes.single().columns.map { columnByName.getValue(it).name })

        val statement = task.atomicTasks.single().statement as SqlDmlStatement.Upsert
        assertEquals(listOf(SqlIdentifier.of("email")), statement.primaryKeys)
        assertEquals(SqlConflictTarget(columns = listOf(SqlIdentifier.of("email"))), statement.conflictTarget)
    }

    @Test
    fun `on conflict infers composite unique index target from table index metadata`() {
        val pojo = UpsertTenantUser(tenantId = 7, email = "ada@example.com", name = "Ada")
        val task = pojo
            .upsert { it.name }
            .onConflict()
            .build()

        val columnByName = pojo.__columns.associateBy { it.columnName }
        assertEquals(listOf("tenant_id", "email"), pojo.__tableIndexes.single().columns.toList())
        assertEquals(listOf("tenantId", "email"), pojo.__tableIndexes.single().columns.map { columnByName.getValue(it).name })

        val statement = task.atomicTasks.single().statement as SqlDmlStatement.Upsert
        assertEquals(listOf(SqlIdentifier.of("tenant_id"), SqlIdentifier.of("email")), statement.primaryKeys)
        assertEquals(
            SqlConflictTarget(columns = listOf(SqlIdentifier.of("tenant_id"), SqlIdentifier.of("email"))),
            statement.conflictTarget
        )
    }

    @Test
    fun `on conflict generates custom primary key before target inference`() {
        val previousGenerator = customIdGenerator
        var calls = 0
        customIdGenerator = object : KIdGenerator<String> {
            override fun nextId(): String = "generated-${++calls}"
        }

        try {
            val task = UpsertCustomIdUser(name = "Ada")
                .upsert { it.name }
                .onConflict()
                .build()

            val atomicTask = task.atomicTasks.single()
            val statement = atomicTask.statement as SqlDmlStatement.Upsert
            assertEquals(listOf(SqlIdentifier.of("id")), statement.primaryKeys)
            assertEquals("generated-1", atomicTask.paramMap["id"])
            assertEquals(1, calls)
        } finally {
            customIdGenerator = previousGenerator
        }
    }

    @Test
    fun `match field upsert reuses one generated custom primary key for probe and insert`() {
        val previousGenerator = customIdGenerator
        var calls = 0
        customIdGenerator = object : KIdGenerator<String> {
            override fun nextId(): String = "generated-${++calls}"
        }

        try {
            val wrapper = UpsertMatchWrapper(rowExists = false)
            val result = UpsertCustomIdUser(name = "Grace")
                .upsert { it.name }
                .on { it.id }
                .cascade(enabled = false)
                .execute(wrapper)

            assertEquals(1, result.affectedRows)
            assertEquals(1, calls)
            assertEquals("generated-1", wrapper.queries.single().params["id"])
            assertEquals("generated-1", wrapper.actions.single().params["id"])
        } finally {
            customIdGenerator = previousGenerator
        }
    }

    @Test
    fun `on conflict strategy fields initialize insert values and update conflict row`() {
        val task = UpsertStrategyUser(id = 10, name = "strategy")
            .upsert { it.name }
            .onConflict()
            .build()

        val atomicTask = task.atomicTasks.single()

        assertEquals(
                "INSERT INTO `upsert_strategy_user` (`id`, `name`, `created_at`, `updated_at`, `deleted`, `version`) " +
                    "VALUES (:id, :name, :createdAt, :updatedAt, :deleted, :version) " +
                    "ON DUPLICATE KEY UPDATE `name` = :name, `updated_at` = :updatedAt, `deleted` = :deleted, `version` = `upsert_strategy_user`.`version` + :version2PlusNew",
            atomicTask.sql
        )
        assertEquals(
            mapOf(
                "id" to 10,
                "name" to "strategy",
                "createdAt" to atomicTask.paramMap["createdAt"],
                "updatedAt" to atomicTask.paramMap["updatedAt"],
                "deleted" to 0,
                "version" to 0,
                "version2PlusNew" to 1,
            ),
            atomicTask.paramMap
        )
    }

    @Test
    fun `match field upsert executes insert when conflict row is absent`() {
        val wrapper = UpsertMatchWrapper(rowExists = false)

        val result = UpsertBehaviorUser(id = 1, name = "inserted", count = 3)
            .upsert { it.name }
            .on { it.id }
            .cascade(enabled = false)
            .execute(wrapper)

        assertEquals(1, result.affectedRows)
        assertEquals(
            listOf(
                QueryShape("SELECT 1 FROM `upsert_behavior_user` WHERE `id` = :id LIMIT 1 FOR UPDATE", mapOf("id" to 1)),
                ActionShape(
                    "INSERT INTO `upsert_behavior_user` (`id`, `name`, `count`) VALUES (:id, :name, :count)",
                    mapOf("id" to 1, "name" to "inserted", "count" to 3),
                    KOperationType.UPSERT,
                    "Upsert"
                )
            ),
            wrapper.shapes()
        )
    }

    @Test
    fun `match field upsert executes update when conflict row exists`() {
        val wrapper = UpsertMatchWrapper(rowExists = true)

        val result = UpsertBehaviorUser(id = 2, name = "updated", count = 4)
            .upsert { it.name }
            .on { it.id }
            .lock()
            .execute(wrapper)

        assertEquals(1, result.affectedRows)
        assertEquals(
            listOf(
                QueryShape("SELECT 1 FROM `upsert_behavior_user` WHERE `id` = :id LIMIT 1 FOR UPDATE", mapOf("id" to 2)),
                ActionShape(
                    "UPDATE `upsert_behavior_user` SET `name` = :nameNew WHERE `id` = :id",
                    mapOf("id" to 2, "nameNew" to "updated"),
                    KOperationType.UPSERT,
                    "Upsert"
                )
            ),
            wrapper.shapes()
        )
    }

    @Test
    fun `match field upsert restores logic deleted row instead of inserting duplicate key`() {
        val wrapper = UpsertMatchWrapper(rowExists = true)

        val result = UpsertStrategyUser(id = 11, name = "restored")
            .upsert { it.name }
            .on { it.id }
            .cascade(enabled = false)
            .execute(wrapper)

        assertEquals(1, result.affectedRows)
        val action = wrapper.actions.single()
        assertEquals(
            listOf(
                QueryShape("SELECT 1 FROM `upsert_strategy_user` WHERE `id` = :id LIMIT 1", mapOf("id" to 11)),
                ActionShape(
                    "UPDATE `upsert_strategy_user` SET `name` = :nameNew, `updated_at` = :updatedAtNew, `deleted` = :deletedNew, `version` = `version` + :version2PlusNew WHERE `id` = :id",
                    mapOf(
                        "id" to 11,
                        "nameNew" to "restored",
                        "updatedAtNew" to action.params["updatedAtNew"],
                        "deletedNew" to 0,
                        "version2PlusNew" to 1,
                    ),
                    KOperationType.UPSERT,
                    "Upsert"
                )
            ),
            wrapper.shapes()
        )
    }

    @Test
    fun `match field upsert build exposes selected action as upsert metadata after execute`() {
        val wrapper = UpsertMatchWrapper(rowExists = true)
        val task = UpsertBehaviorUser(id = 3, name = "metadata", count = 5)
            .upsert { it.name }
            .on { it.id }
            .cascade(enabled = false)
            .build(wrapper)

        assertEquals(0, task.atomicTasks.size)

        task.execute(wrapper)

        val atomicTask = task.atomicTasks.single()
        assertEquals(KOperationType.UPSERT, atomicTask.operationType)
        assertIs<SqlDmlStatement.Upsert>(atomicTask.statement)
    }

    @Test
    fun `field callbacks fail fast when upsert receivers return no fields`() {
        assertEquals(
            listOf(
                EmptyFieldsException::class,
                EmptyFieldsException::class,
                EmptyFieldsException::class,
                EmptyFieldsException::class
            ),
            listOf(
                assertFailsWith<EmptyFieldsException> { UpsertBehaviorUser().upsert { emptyList<Any?>() } }::class,
                assertFailsWith<EmptyFieldsException> { UpsertBehaviorUser().upsert().on { emptyList<Any?>() } }::class,
                assertFailsWith<EmptyFieldsException> { UpsertBehaviorUser().upsert().set(null) }::class,
                assertFailsWith<EmptyFieldsException> { UpsertBehaviorUser().upsert().cascade(null) }::class
            )
        )
    }

    @Test
    fun `cascade reference callback accepts class qualified references`() {
        val task = CarDetails(id = 1, carId = 2)
            .upsert { it.vin }
            .on { it.id }
            .cascade { [CarDetails::car] }
            .onConflict()
            .build()

        assertEquals(KOperationType.UPSERT, task.atomicTasks.single().operationType)
    }
}

@Table("upsert_behavior_user")
data class UpsertBehaviorUser(
    @PrimaryKey
    var id: Int? = null,
    var name: String? = null,
    var count: Int? = null
) : KPojo

@Table("upsert_global_key_user")
data class UpsertGlobalKeyUser(
    var code: String? = null,
    var name: String? = null,
) : KPojo

@Table("upsert_unique_user")
@TableIndex("uk_upsert_unique_user_email", ["email"], type = "UNIQUE")
data class UpsertUniqueUser(
    @PrimaryKey(identity = true)
    var id: Int? = null,
    var email: String? = null,
    var name: String? = null,
) : KPojo

@Table("upsert_tenant_user")
@TableIndex("uk_upsert_tenant_user_tenant_email", ["tenant_id", "email"], type = "UNIQUE")
data class UpsertTenantUser(
    @PrimaryKey(identity = true)
    var id: Int? = null,
    var tenantId: Int? = null,
    var email: String? = null,
    var name: String? = null,
) : KPojo

@Table("upsert_custom_id_user")
data class UpsertCustomIdUser(
    @PrimaryKey(custom = true)
    var id: String? = null,
    var name: String? = null,
) : KPojo

@Table("upsert_strategy_user")
data class UpsertStrategyUser(
    @PrimaryKey
    var id: Int? = null,
    var name: String? = null,
    @CreateTime
    var createdAt: LocalDateTime? = null,
    @UpdateTime
    var updatedAt: LocalDateTime? = null,
    @LogicDelete
    var deleted: Boolean? = null,
    @Version
    var version: Int? = null
) : KPojo

private data class QueryShape(
    val sql: String,
    val params: Map<String, Any?>
)

private data class ActionShape(
    val sql: String,
    val params: Map<String, Any?>,
    val operationType: KOperationType,
    val statementType: String?
)

private class UpsertMatchWrapper(
    private val rowExists: Boolean
) : SampleMysqlJdbcWrapper() {
    val queries = mutableListOf<QueryShape>()
    val actions = mutableListOf<ActionShape>()

    override fun first(task: KAtomicQueryTask): Any? {
        queries += QueryShape(task.sql, task.paramMap)
        return 1.takeIf { rowExists }
    }

    override fun update(task: KAtomicActionTask): Int {
        actions += ActionShape(task.sql, task.paramMap, task.operationType, task.statement?.let { it::class.simpleName })
        return 1
    }

    override fun <T> transact(isolation: TransactionIsolation?, timeout: Int?, block: TransactionScope.() -> T): T {
        return TransactionScope().block()
    }

    fun shapes(): List<Any> = queries + actions
}
