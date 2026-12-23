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

package com.kotlinorm.orm.insert

import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForInsertSelect
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.functions.compiledInsertRow
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.beans.subquery.SubqueryIdentityArchive
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryOrderArchive
import com.kotlinorm.beans.subquery.SubqueryStrategyArchive
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.orm.union.union
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.ToInsertSelect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal data class InsertIdArchive(@PrimaryKey var id: Int? = null) : KPojo

class InsertSelectSqlTest : MysqlTestBase() {
    @Test
    fun insertCascadeRequiresAReferenceWhenASelectorIsProvided() {
        // Use a mapped primary key so validation reaches the cascade selector.
        val clause = InsertIdArchive(id = 9).insert()
        assertFailsWith<EmptyFieldsException> { clause.cascade(null) }
        assertFailsWith<EmptyFieldsException> { clause.cascade { emptyList<Any?>() } }
    }

    @Test
    fun callbackCannotMixRowsWithExistingValuesInEitherOrder() {
        val flat = KTableForInsertSelect<SubqueryOrder>()
        flat.addValue(listOf(1, 2))
        assertFailsWith<IllegalArgumentException> { compiledInsertRow(flat, 3) }
        assertEquals(listOf(listOf(listOf(1, 2))), flat.rows)
        val nested = KTableForInsertSelect<SubqueryOrder>()
        compiledInsertRow(nested, 1)
        nested.values.add(3)
        assertFailsWith<IllegalArgumentException> { nested.rows }
    }

    /**
     * A target-aware mapping replaces the selection on both UNION branches.
     * Binding the constant once keeps both filters independent of the target row.
     */
    @Test
    fun unionTargetMappingPreservesBothPredicatesAndBindsOneValue() {
        val query = union(
            SubqueryOrder().select { it.id }.where { it.status == 8 },
            SubqueryOrder().select { it.id }.where { it.status == 9 }
        )
        val mapping: (List<Field>) -> List<Any?> = { fields ->
            assertEquals(listOf("id"), fields.map { it.name })
            listOf(11)
        }
        val values = linkedMapOf<String, Any?>()
        val statement = InsertIdArchive().insert().fromSource(query, mapping).toSqlStatement(values)
        val union = assertIs<SqlQuery.Set>(assertIs<SqlInsertMode.Subquery>(statement.mode).query)
        // Only the projections are identical. Each WHERE still owns its own status parameter.
        assertEquals(assertIs<SqlQuery.Select>(union.left).select, assertIs<SqlQuery.Select>(union.right).select)
        assertEquals(mapOf("status" to 8, "status@1" to 9, "id" to 11), values.toMap())
    }

    @Test
    fun `one column rows preserve source paging and arithmetic`() {
        val (sql, _) = SubqueryOrder().select().orderBy { it.id }.take(2)
            .insertInto<InsertIdArchive> { [[it.id], [it.id + 1]] }
            .build()
        val branches = sql.split(" UNION ALL ")
        assertEquals(2, branches.size)
        assertTrue(branches.all { "ORDER BY" in it && "LIMIT" in it })
        assertTrue("`kronos_insert_source`.`id` +" in branches.last())
    }

    /**
     * A filtered source reserves :status before the mapping is expanded.
     * Each branch keeps that same source binding and allocates independent target
     * parameters in row order, even when two cells have the same target name.
     */
    @Test
    fun `insert rows preserve source parameters and allocate target bindings in order`() {
        val (sql, params) = SubqueryOrder().select().where { it.status == 36 }
            .insertInto<SubqueryOrderArchive> { [[it.id, 41, 42], [it.id, 43, 44]] }
            .build()

        // Both branches read the filtered source, never the unfiltered base table.
        val branches = sql.split(" UNION ALL ")
        assertEquals(2, branches.size)
        assertTrue(branches.all { "WHERE `tb_subquery_order`.`status` = :status" in it })
        assertTrue(":userId, :status@1" in branches.first())
        assertTrue(":userId@1, :status@2" in branches.last())
        assertEquals(
            mapOf("status" to 36, "userId" to 41, "status@1" to 42, "userId@1" to 43, "status@2" to 44),
            params
        )
    }

    @Test
    fun `insert rows must match the target after insert policies are applied`() {
        // The target is unknown where this reusable callback is defined.
        val rows: ToInsertSelect<SubqueryOrder, Any?> = { [[it.id], [it.id + 1]] }
        assertFailsWith<IllegalArgumentException> {
            SubqueryOrder().select()
                .insertInto<SubqueryOrderArchive>(rows)
                .build()
        }
    }

    @Test
    fun `runtime callbacks reject empty ragged and mixed insert rows`() {
        val scope = KTableForInsertSelect<SubqueryOrder>()
        assertFailsWith<IllegalArgumentException> { compiledInsertRow(scope) }
        compiledInsertRow(scope, 1)
        assertFailsWith<IllegalArgumentException> { compiledInsertRow(scope, 2, 3) }
        assertFailsWith<IllegalArgumentException> { scope.addValue(4) }
    }

    @Test
    fun `insertInto keeps source filter and explicit value bindings`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where { it.status == 36 }
            .insertInto<SubqueryOrderArchive> { [it.id, null, 99] }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, NULL, :status@1 FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 36, "status@1" to 99), params)
    }

    @Test
    fun `selectable source renders insert select`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.id,
                    it.userId,
                    it.status
                ]
            }
            .where { it.status == 13 }
            .insert<SubqueryOrderArchive>()
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 13), params)
    }

    @Test
    fun `explicit values render mapped select list`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where { it.status == 36 }
            .insert<SubqueryOrderArchive> {
                [
                    it.id,
                    null,
                    99
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, NULL, :status@1 FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 36, "status@1" to 99), params)
    }

    @Test
    fun `source params use transformer safe conversion`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where { it.status == 36 }
            .patch("status" to "36")
            .insert<SubqueryOrderArchive> {
                [
                    it.id,
                    null,
                    99
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, NULL, :status@1 FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 36, "status@1" to 99), params)
    }

    @Test
    fun `default target field list excludes identity primary key`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.userId,
                    it.status
                ]
            }
            .where { it.status == 47 }
            .insert<SubqueryIdentityArchive>()
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_identity_archive` (`user_id`, `status`) SELECT `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 47), params)
    }

    @Test
    fun `explicit values map by full target insertable field order`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where { it.status == 48 }
            .insert<SubqueryStrategyArchive> {
                [
                    it.userId,
                    it.status,
                    7,
                    null,
                    null,
                    0
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_strategy_archive` (`user_id`, `status`, `flag`, `create_time`, `update_time`, `deleted`) SELECT `tb_subquery_order`.`user_id`, `status`, :flag, NULL, NULL, :deleted FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 48, "flag" to 7, "deleted" to 0), params)
    }

    @Test
    fun `derived selectable source renders insert select`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where { it.status == 41 }
            .select {
                [
                    it.id,
                    it.userId,
                    it.status
                ]
            }
            .where { it.userId == 42 }
            .insert<SubqueryOrderArchive>()
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `q`.`id`, `q`.`userId`, `q`.`status` FROM (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status) AS `q` WHERE `q`.`userId` = :userId",
            sql
        )
        assertEquals(mapOf("status" to 41, "userId" to 42), params)
    }

    @Test
    fun `join source renders insert select`() {
        val joinQuery = SubqueryUser().join(SubqueryOrder()) { user, order ->
            leftJoin { user.id == order.userId }.select {
                [
                    user.id,
                    order.userId,
                    order.status
                ]
            }.where { user.id == 33 }
        }

        val (sql, params) = joinQuery
            .insert<SubqueryOrderArchive>()
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `tb_subquery_user`.`id` AS `id`, `tb_subquery_order`.`user_id` AS `userId`, `tb_subquery_order`.`status` AS `status` FROM `tb_subquery_user` LEFT JOIN `tb_subquery_order` ON `tb_subquery_user`.`id` = `tb_subquery_order`.`user_id` WHERE `tb_subquery_user`.`id` = :id",
            sql
        )
        assertEquals(mapOf("id" to 33), params)
    }

    @Test
    fun `union source renders insert select`() {
        val unionQuery = union(
            SubqueryOrder()
                .select { [it.id, it.userId, it.status] }
                .where { it.status == 34 },
            SubqueryOrder()
                .select { [it.id, it.userId, it.status] }
                .where { it.status == 35 }
        )

        val (sql, params) = unionQuery
            .insert<SubqueryOrderArchive>()
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status) UNION (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status@1)",
            sql
        )
        assertEquals(mapOf("status" to 34, "status@1" to 35), params)
    }

    @Test
    fun `union source with explicit values rewrites each branch and params`() {
        val unionQuery = union(
            SubqueryOrder()
                .select { [it.id, it.userId, it.status] }
                .where { it.status == 45 },
            SubqueryOrder()
                .select { [it.id, it.userId, it.status] }
                .where { it.status == 46 }
        )

        val (sql, params) = unionQuery
            .insert<SubqueryOrderArchive> {
                [
                    it.userId,
                    null,
                    99
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) (SELECT `user_id`, NULL, :status@2 FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status) UNION (SELECT `user_id`, NULL, :status@2 FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status@1)",
            sql
        )
        assertEquals(mapOf("status" to 45, "status@1" to 46, "status@2" to 99), params)
    }

    @Test
    fun `explicit values can reference source fields after source select list rewrite`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.id,
                    it.userId,
                    it.status
                ]
            }
            .where { it.status == 36 }
            .insert<SubqueryOrderArchive> {
                [
                    it.userId,
                    null,
                    99
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `user_id`, NULL, :status@1 FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 36, "status@1" to 99), params)
    }

    @Test
    fun `explicit values can include expression and scalar subquery`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.id,
                    it.userId,
                    it.status
                ]
            }
            .where { it.status == 37 }
            .insert<SubqueryOrderArchive> {
                [
                    it.id,
                    it.userId + 1,
                    SubqueryOrder()
                        .select { it.status }
                        .where { it.userId == 38 }
                        .take(1)
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, (`user_id` + 1), (SELECT `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`user_id` = :userId LIMIT 1) FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 37, "userId" to 38), params)
    }

    @Test
    fun `explicit scalar subquery value renames colliding params`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.id,
                    it.userId,
                    it.status
                ]
            }
            .where { it.status == 37 }
            .insert<SubqueryOrderArchive> {
                [
                    it.id,
                    it.userId,
                    SubqueryOrder()
                        .select { it.status }
                        .where { it.status == 38 }
                        .take(1)
                ]
            }
            .build()

        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, `user_id`, (SELECT `status` FROM `tb_subquery_order` WHERE `status` = :status@1 LIMIT 1) FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 37, "status@1" to 38), params)
    }

}
