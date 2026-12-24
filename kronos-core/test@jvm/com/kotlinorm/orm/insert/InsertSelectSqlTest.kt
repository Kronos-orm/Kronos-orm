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
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.functions.compiledInsertRow
import com.kotlinorm.functions.compiledInsertSlot
import com.kotlinorm.database.SqlManager
import kotlin.reflect.typeOf
import kotlin.test.assertSame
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
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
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
    fun insertSelectStatementReturnsCompiledSourceSlotBindings() {
        val query = SubqueryOrder().select()
        val slot = SqlParameter.SlotRef("insert_select_statement_slot_test", 0)
        val status = query.context.allColumns.single { it.name == "status" }
        query.context.where = SqlExpr.Binary(
            SqlExpr.Column(query.context.tableName, status.columnName),
            SqlBinaryOperator.Equal,
            SqlExpr.Parameter(slot)
        )
        query.context.compiledSqlSlots.bind(slot, SqlSlotBinding(17, status))

        val bindings = SqlSlotBindings()
        val statement = query.insertInto<SubqueryOrderArchive>().toSqlStatement(
            parameterValues = linkedMapOf(),
            wrapper = SampleMysqlJdbcWrapper(),
            slotBindings = bindings
        )

        assertIs<SqlInsertMode.Subquery>(statement.mode)
        assertEquals(17, bindings.binding(slot, 0).value)
    }

    @Test
    fun multiRowInsertSelectRepeatsSourceSlotBindingsForEachBranch() {
        val query = SubqueryOrder().select()
        val slot = SqlParameter.SlotRef("insert_select_repeated_source_slot_test", 0)
        val status = query.context.allColumns.single { it.name == "status" }
        query.context.where = SqlExpr.Binary(
            SqlExpr.Column(query.context.tableName, status.columnName),
            SqlBinaryOperator.Equal,
            SqlExpr.Parameter(slot)
        )
        query.context.compiledSqlSlots.bind(slot, SqlSlotBinding(36, status))

        val insert = query.insertInto<InsertIdArchive> { [[21], [22]] }
        val task = insert.build(SampleMysqlJdbcWrapper()).component3().single()

        assertEquals(listOf(21, 36, 22, 36), task.parsed().jdbcParamList.toList())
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
        val (sql, params, tasks) = SubqueryOrder()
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

        // A matching outer output label must not replace a qualified column in the
        // inner query. The inner placeholder appears first despite being allocated last.
        assertEquals(
            "INSERT INTO `tb_subquery_order_archive` (`id`, `user_id`, `status`) SELECT `id`, `user_id`, (SELECT `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status@1 LIMIT 1) FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 37, "status@1" to 38), params)
        assertEquals(listOf(38, 37), tasks.single().parsed().jdbcParamList.toList())
    }


    /** A fresh slot frame shares the entire VALUES shape, never a previous row's values. */
    @Test
    fun insertValuesReuseAndComposeIndependentRows() {
        val wrapper = SampleMysqlJdbcWrapper()
        val first = SqlSlotBindings()
        val second = SqlSlotBindings()
        val a = InsertIdArchive(11).insert().toSqlStatement(wrapper = wrapper, slotBindings = first)
        val b = InsertIdArchive(42).insert().toSqlStatement(wrapper = wrapper, slotBindings = second)
        assertSame(a, b)
        assertEquals(11, SqlManager.renderStatement(wrapper, a, slotBindings = first).parameters.values.single())
        assertEquals(42, SqlManager.renderStatement(wrapper, b, slotBindings = second).parameters.values.single())
        val c = InsertIdArchive(63).insert().toSqlStatement(wrapper = wrapper, slotBindings = first)
        val rows = assertIs<SqlInsertMode.Values>(a.mode).values + assertIs<SqlInsertMode.Values>(c.mode).values
        val batch = a.copy(mode = SqlInsertMode.Values(rows))
        assertEquals(listOf(11, 63), SqlManager.renderStatement(wrapper, batch, slotBindings = first).parameters.values.toList())
    }

    /**
     * Use the public DSL so the compiler must lower the captured Int itself.
     * The projection parameter is reusable, while each task owns the captured value
     * even when it is parsed after the following call to the same mapping.
     */
    @Test
    fun compiledInsertMappingReusesTheSlotButNotItsValue() {
        val wrapper = SampleMysqlJdbcWrapper()
        fun capture(value: Int) = SubqueryOrder().select()
            .insertInto<InsertIdArchive> { [value] }
            .build(wrapper).atomicTasks.single()

        fun mappedParameter(statement: Any?): SqlExpr.Parameter {
            val insert = assertIs<com.kotlinorm.syntax.statement.SqlDmlStatement.Insert>(statement)
            val source = assertIs<SqlInsertMode.Subquery>(insert.mode)
            val selection = assertIs<SqlQuery.Select>(source.query)
            return assertIs<SqlExpr.Parameter>(assertIs<SqlSelectItem.Expr>(selection.select.single()).expr)
        }

        val first = capture(32)
        val second = capture(45)
        val parameter = mappedParameter(first.statement)
        assertIs<SqlParameter.SlotRef>(parameter.parameter)
        assertSame(parameter, mappedParameter(second.statement))
        assertEquals(listOf(45), second.parsed().jdbcParamList.toList())
        assertEquals(listOf(32), first.parsed().jdbcParamList.toList())
    }

    /** Reuse one call site in two projections and the original source filter. */
    @Test
    fun insertSelectSeparatesMappingAndSourceSlots() {
        val query = SubqueryOrder().select()
        val slot = SqlParameter.SlotRef("source_and_cell", 0)
        query.context.where = SqlExpr.Binary(SqlExpr.Column(columnName = "id"), SqlBinaryOperator.Equal, SqlExpr.Parameter(slot))
        query.context.compiledSqlSlots.bind(slot, SqlSlotBinding(87, null))
        // Pass the recorder as a function reference to avoid lowering the helper calls as
        // another layer of insert mapping.
        fun KTableForInsertSelect<SubqueryOrder>.record(row: SubqueryOrder): Any? {
            compiledInsertRow(this, compiledInsertSlot("source_and_cell", 14, typeOf<Int>()))
            return compiledInsertRow(this, compiledInsertSlot("source_and_cell", 26, typeOf<Int>()))
        }
        val clause = InsertIdArchive().insert().fromSource(query, KTableForInsertSelect<SubqueryOrder>::record)
        val task = clause.build(SampleMysqlJdbcWrapper()).atomicTasks.single()
        assertEquals(listOf(14, 87, 26, 87), task.parsed().jdbcParamList.toList())
    }
}
