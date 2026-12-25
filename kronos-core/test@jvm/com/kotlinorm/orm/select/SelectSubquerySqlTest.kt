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

package com.kotlinorm.orm.select

import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.beans.subquery.SubqueryLogicUser
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SelectSubquerySqlTest : MysqlTestBase() {
    @Test
    fun `where supports field in and not in selectable subquery`() {
        val (inSql, inParams) = SubqueryUser()
            .select()
            .where {
                it.id in SubqueryOrder()
                    .select { order -> order.userId }
                    .where { order -> order.status == 1 }
            }
            .build()

        val (notInSql, notInParams) = SubqueryUser()
            .select()
            .where {
                it.id !in SubqueryOrder()
                    .select { order -> order.userId }
                    .where { order -> order.status == 2 }
            }
            .build()

        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` IN (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status)",
            inSql
        )
        assertEquals(mapOf("status" to 1), inParams)
        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` NOT IN (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status)",
            notInSql
        )
        assertEquals(mapOf("status" to 2), notInParams)
    }

    @Test
    fun `where supports row tuple in and not in selectable subquery`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where {
                [it.userId, it.status] in SubqueryOrder()
                    .select { order -> [order.userId, order.status] }
                    .where { order -> order.status == 17 }
            }
            .build()

        val (notInSql, notInParams) = SubqueryOrder()
            .select()
            .where {
                [it.userId, it.status] !in SubqueryOrder()
                    .select { order -> [order.userId, order.status] }
                    .where { order -> order.status == 20 }
            }
            .build()

        assertEquals(
            "SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE (`tb_subquery_order`.`user_id`, `tb_subquery_order`.`status`) IN (SELECT `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status)",
            sql
        )
        assertEquals(mapOf("status" to 17), params)
        assertEquals(
            "SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE (`tb_subquery_order`.`user_id`, `tb_subquery_order`.`status`) NOT IN (SELECT `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status)",
            notInSql
        )
        assertEquals(mapOf("status" to 20), notInParams)
    }

    @Test
    fun `where subquery parameter suffixes use transformer safe conversion`() {
        val (sql, params) = SubqueryOrder()
            .select()
            .where {
                (it.status == 36) &&
                        (it.userId in SubqueryOrder()
                            .select { order -> order.userId }
                            .where { order -> order.status == 37 })
            }
            .patch("status" to "36", "status@1" to "37")
            .build()

        assertEquals(
            "SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status AND `tb_subquery_order`.`user_id` IN (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status@1)",
            sql
        )
        assertEquals(mapOf("status" to 36, "status@1" to 37), params)
    }

    @Suppress("CAST_NEVER_SUCCEEDS")
    @Test
    fun `where scalar subquery type hint does not change sql`() {
        val (sql, params) = SubqueryUser()
            .select()
            .where {
                it.id > (SubqueryOrder()
                    .select { order -> order.userId }
                    .where { order -> order.status == 33 }
                    .take(1) as Int?)
            }
            .build()

        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` > (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status LIMIT 1)",
            sql
        )
        assertEquals(mapOf("status" to 33), params)
    }

    @Test
    fun `select item supports aliased scalar subquery`() {
        val (sql, params) = SubqueryUser()
            .select {
                [
                    it.id,
                    SubqueryOrder()
                        .select { order -> order.userId }
                        .where { order -> order.status == 6 }
                        .take(1)
                        .alias("lastOrderUserId"),
                    it.name
                ]
            }
            .build()

        assertEquals(
            "SELECT `id`, (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status LIMIT 1) AS `lastOrderUserId`, `name` FROM `tb_subquery_user`",
            sql
        )
        assertEquals(mapOf("status" to 6), params)
    }

    @Test
    fun `entity where then select preserves the full inner query and outer projection`() {
        val rows = SubqueryUser().where { it.id == 1 }
        val (sql, params) = rows.select { [it.name] }.where { it.name == "Ada" }.build()
        val (explicitSql, explicitParams) = SubqueryUser().select().where { it.id == 1 }
            .select { [it.name] }.where { it.name == "Ada" }.build()
        assertEquals(explicitSql, sql)
        assertEquals(explicitParams, params)
        assertEquals(mapOf("id" to 1, "name" to "Ada"), params)
    }

    @Test
    fun `qualify filters the selected alias outside the source query`() {
        val projected = SubqueryUser().select { [it.id.alias("uid")] }.where { it.id == 1 }
        val (sql, params) = projected.qualify { it.uid == 2 }.build()
        val (explicitSql, explicitParams) = projected.select().where { it.uid == 2 }.build()
        assertEquals(explicitSql, sql)
        assertEquals(explicitParams, params)
        assertTrue(sql.contains("WHERE `q`.`uid` ="))
    }

    /**
     * The first select establishes the inner query. The second projects that query's
     * output, so its predicate must reference the derived alias instead of the entity.
     */
    @Test
    fun `selectable source can be filtered in the next query layer`() {
        val (sql, params) = SubqueryUser()
            .select()
            .where { it.id == 1 }
            // Explicitly project the inner result before applying the outer predicate.
            .select { [it.id, it.name] }
            .where { it.name == "Ada" }
            .build()

        assertEquals(
            "SELECT `q`.`id`, `q`.`name` FROM (SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` = :id) AS `q` WHERE `q`.`name` = :name",
            sql
        )
        assertEquals(mapOf("id" to 1, "name" to "Ada"), params)
    }

    /**
     * A direct entity predicate belongs to its first SELECT. Adding a second predicate
     * after the projection must preserve both conditions on that same physical table.
     */
    @Test
    fun `both predicates stay in the selected query layer`() {
        val (sql, params) = SubqueryUser()
            .select { [it.id, it.name] }
            .where { it.id == 1 }
            .where { it.name == "Ada" }
            .build()

        // Neither predicate should move into an implicit subquery or lose its binding.
        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` = :id AND `tb_subquery_user`.`name` = :name",
            sql
        )
        assertEquals(mapOf("id" to 1, "name" to "Ada"), params)
    }

    /**
     * A generic selectable exposes only result rows. Its where extension starts
     * an outer query, equivalent to explicitly selecting from the concrete clause.
     * Both paths must preserve the inner predicate and its independent parameters.
     */
    @Test
    fun `where on a generic selectable matches an explicit derived query`() {
        val source: KSelectable<SubqueryUser> = SubqueryUser().select().where { it.id == 1 }
        val (filteredSql, filteredParams) = source.where { it.name == "Ada" }.build()
        // The concrete clause would apply where to its original layer without select().
        val (manualSql, manualParams) = SubqueryUser()
            .select { [it.id, it.name] }
            .where { it.id == 1 }
            .select()
            .where { it.name == "Ada" }
            .build()

        val expectedSql =
            "SELECT `q`.`id`, `q`.`name` FROM (SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` = :id) AS `q` WHERE `q`.`name` = :name"
        val expectedParams = mapOf("id" to 1, "name" to "Ada")
        assertEquals(expectedSql, filteredSql)
        assertEquals(expectedParams, filteredParams)
        assertEquals(expectedSql, manualSql)
        assertEquals(expectedParams, manualParams)
    }

    @Test
    fun `outer where renames colliding inner and outer parameters`() {
        val (sql, params) = SubqueryOrder()
            .select { [it.id, it.status] }
            .where { it.status == 10 }
            .select()
            .where { it.status == 20 }
            .build()

        assertEquals(
            "SELECT `q`.`id`, `q`.`status` FROM (SELECT `id`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status@1) AS `q` WHERE `q`.`status` = :status",
            sql
        )
        assertEquals(mapOf("status" to 20, "status@1" to 10), params)
    }

    @Test
    fun `each nested select applies where to its own layer`() {
        val (sql, params) = SubqueryOrder()
            .select { [it.id, it.status] }
            .select()
            .where { it.status > 1 }
            .select()
            .where { it.status < 3 }
            .build()

        assertEquals(
            "SELECT `q`.`id`, `q`.`status` FROM (SELECT `q`.`id`, `q`.`status` FROM (SELECT `id`, `status` FROM `tb_subquery_order`) AS `q` WHERE `q`.`status` > :statusMin) AS `q` WHERE `q`.`status` < :statusMax",
            sql
        )
        assertEquals(mapOf("statusMin" to 1, "statusMax" to 3), params)
    }

    @Test
    fun `outer where keeps logic delete predicate in the inner query`() {
        val (sql, params) = SubqueryLogicUser()
            .select { [it.id, it.deleted] }
            .select()
            .where { it.id > 1 }
            .build()

        assertEquals(
            "SELECT `q`.`id`, `q`.`deleted` FROM (SELECT `id`, `deleted` FROM `tb_subquery_logic_user` WHERE `deleted` = 0) AS `q` WHERE `q`.`id` > :idMin",
            sql
        )
        assertEquals(mapOf("idMin" to 1), params)
    }

    @Test
    fun `outer where preserves distinct ordering and limit in the inner query`() {
        val (sql, params) = SubqueryOrder()
            .select { [it.id, it.status] }
            .distinct()
            .orderBy { it.status.desc() }
            .take(2)
            .select()
            .where { it.status > 1 }
            .build()

        assertEquals(
            "SELECT `q`.`id`, `q`.`status` FROM (SELECT DISTINCT `id`, `status` FROM `tb_subquery_order` ORDER BY `status` DESC LIMIT 2) AS `q` WHERE `q`.`status` > :statusMin",
            sql
        )
        assertEquals(mapOf("statusMin" to 1), params)
    }

    @Test
    fun `outer where preserves grouping having ordering and pagination in the inner query`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.status,
                    count(it.id).alias("total"),
                ]
            }
            .groupBy { it.status }
            .having { count(it.id) > 1 }
            .orderBy { it.status.asc() }
            .page(2, 3)
            .select()
            .where { it.total > 2 }
            .build()

        assertEquals(
            "SELECT `q`.`status`, `q`.`total` FROM (SELECT `status`, COUNT(`id`) AS total FROM `tb_subquery_order` GROUP BY `status` HAVING COUNT(`id`) > :countMin ORDER BY `status` ASC LIMIT 3 OFFSET 3) AS `q` WHERE `q`.`total` > :totalMin",
            sql
        )
        // The outer comparison binds against the projected Long COUNT column.
        assertEquals(mapOf<String, Any?>("totalMin" to 2L, "countMin" to 1), params)
    }

    @Test
    fun `whole row sort preserves descending order for every column`() {
        val items = SubqueryUser().select().orderBy { user -> user.desc() }.context.orderByItems
        assertEquals(listOf("id", "name"), items.map { (it as SelectOrderItem.FieldItem).field.name })
        assertEquals(listOf(SqlOrdering.Desc, SqlOrdering.Desc), items.map { it.ordering })
    }

    @Test
    fun `ordered scalar subquery keeps its parameters and surrounding sort fields`() {
        val clause = SubqueryUser().select().orderBy { user ->
            [
                user.id.asc(),
                SubqueryOrder().select { order -> order.status }.where { order -> order.userId == 29 }.take(1).desc(),
                user.name.desc()
            ]
        }
        val items = clause.context.orderByItems
        assertEquals(listOf("FieldItem", "SelectableItem", "FieldItem"), items.map { it::class.simpleName })
        assertEquals(listOf(SqlOrdering.Asc, SqlOrdering.Desc, SqlOrdering.Desc), items.map { it.ordering })
        val (_, params) = clause.build()
        assertEquals(mapOf("userId" to 29), params)
    }

    @Test
    fun `order by supports scalar subquery`() {
        val (sql, params) = SubqueryUser()
            .select()
            .orderBy {
                addSortSubquery(
                    SubqueryOrder()
                        .select { order -> order.status }
                        .where { order -> order.userId == 29 }
                        .take(1),
                    SqlOrdering.Desc
                )
            }
            .build()

        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` ORDER BY (SELECT `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`user_id` = :userId LIMIT 1) DESC",
            sql
        )
        assertEquals(mapOf("userId" to 29), params)
    }

    @Test
    fun `where supports exists and not exists selectable subquery`() {
        val (existsSql, existsParams) = SubqueryUser()
            .select()
            .where {
                exists(
                    SubqueryOrder()
                        .select()
                        .where { order -> order.status == 7 }
                )
            }
            .build()

        val (notExistsSql, notExistsParams) = SubqueryUser()
            .select()
            .where {
                !exists(
                    SubqueryOrder()
                        .select()
                        .where { order -> order.status == 8 }
                )
            }
            .build()

        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE EXISTS (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status)",
            existsSql
        )
        assertEquals(mapOf("status" to 7), existsParams)
        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE NOT EXISTS (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status)",
            notExistsSql
        )
        assertEquals(mapOf("status" to 8), notExistsParams)
    }

    @Test
    fun `where correlated exists qualifies outer field`() {
        val (sql, params) = SubqueryUser()
            .select()
            .where {
                exists(
                    SubqueryOrder()
                        .select()
                        .where { order -> order.userId == it.id && order.status == 9 }
                )
            }
            .build()

        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE EXISTS (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`user_id` = `tb_subquery_user`.`id` AND `tb_subquery_order`.`status` = :status)",
            sql
        )
        assertEquals(mapOf("status" to 9), params)
    }

    @Test
    fun `where combines in exists and scalar subquery with colliding parameter names`() {
        val (sql, params) = SubqueryUser()
            .select { [it.id, it.name] }
            .where { user ->
                (user.id in SubqueryOrder()
                    .select { order -> order.userId }
                    .where { order -> order.status == 50 }) &&
                        exists(
                            SubqueryOrder()
                                .select()
                                .where { order -> order.userId == user.id && order.status == 51 }
                        ) &&
                        (user.id > SubqueryOrder()
                            .select { order -> order.userId }
                            .where { order -> order.status == 52 }
                            .take(1))
            }
            .build()

        assertEquals(
            "SELECT `id`, `name` FROM `tb_subquery_user` WHERE `tb_subquery_user`.`id` IN (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status) AND EXISTS (SELECT `id`, `user_id` AS `userId`, `status` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`user_id` = `tb_subquery_user`.`id` AND `tb_subquery_order`.`status` = :status@1) AND `tb_subquery_user`.`id` > (SELECT `user_id` AS `userId` FROM `tb_subquery_order` WHERE `tb_subquery_order`.`status` = :status@2 LIMIT 1)",
            sql
        )
        assertEquals(mapOf("status" to 50, "status@1" to 51, "status@2" to 52), params)
    }

    @Test
    fun `window alias can be filtered in next layer`() {
        val ranked = SubqueryOrder()
            .select {
                [
                    it.id,
                    it.userId,
                    it.status,
                    rowNumber()
                        .over {
                            partitionBy(it.userId)
                            orderBy(it.status.asc())
                        }
                        .alias("rn")
                ]
            }

        val (sql, params) = ranked
            .select { [it.id, it.userId, it.status] }
            .where { it.rn == 1 }
            .build()

        assertEquals(
            "SELECT `q`.`id`, `q`.`userId`, `q`.`status` FROM (SELECT `id`, `user_id` AS `userId`, `status`, ROW_NUMBER() OVER (PARTITION BY `user_id` ORDER BY `status` ASC) AS rn FROM `tb_subquery_order`) AS `q` WHERE `q`.`rn` = :rn",
            sql
        )
        assertEquals(mapOf("rn" to 1), params)
    }

    @Test
    fun `window alias can be ordered in current layer`() {
        val (sql, params) = SubqueryOrder()
            .select {
                [
                    it.id,
                    rowNumber()
                        .over {
                            partitionBy(it.userId)
                            orderBy(it.status.desc())
                        }
                        .alias("rn")
                ]
            }
            .orderBy { it.rn.asc() }
            .build()

        assertEquals(
            "SELECT `id`, ROW_NUMBER() OVER (PARTITION BY `user_id` ORDER BY `status` DESC) AS rn FROM `tb_subquery_order` ORDER BY `rn` ASC",
            sql
        )
        assertEquals(emptyMap(), params)
    }

    @Test
    fun `derived source keeps logical output names for where and order by`() {
        val source = SourceBindingUser()
            .select { [it.id, it.userName, it.createTime] }

        val (sql, params) = source
            .select { [it.userName, it.createTime] }
            .where { it.userName == "Ada" }
            .orderBy { it.createTime.desc() }
            .build()

        assertEquals(
            "SELECT `q`.`userName`, `q`.`createTime` FROM (SELECT `id`, `user_name` AS `userName`, `create_time` AS `createTime` FROM `tb_source_binding_user`) AS `q` WHERE `q`.`userName` = :userName ORDER BY `q`.`createTime` DESC",
            sql
        )
        assertEquals(mapOf("userName" to "Ada"), params)
    }

    @Test
    fun `derived source from kpojo expansion and window alias keeps logical output names`() {
        val ranked = SourceBindingUser()
            .select {
                [
                    it,
                    rowNumber()
                        .over {
                            partitionBy(it.age)
                            orderBy(it.createTime.desc())
                        }
                        .alias("rn"),
                ]
            }

        val (sql, params) = ranked
            .select { [it.userName, it.createTime, it.rn] }
            .where { it.rn == 1 }
            .orderBy { it.userName.asc() }
            .build()

        assertEquals(
            "SELECT `q`.`userName`, `q`.`createTime`, `q`.`rn` FROM (SELECT `id`, `user_name` AS `userName`, `age`, `create_time` AS `createTime`, `update_time` AS `updateTime`, ROW_NUMBER() OVER (PARTITION BY `age` ORDER BY `create_time` DESC) AS rn FROM `tb_source_binding_user`) AS `q` WHERE `q`.`rn` = :rn ORDER BY `q`.`userName` ASC",
            sql
        )
        assertEquals(mapOf("rn" to 1), params)
    }

    @Test
    fun `derived source from kpojo exclusion supports where group by having and order by`() {
        val source = SourceBindingUser()
            .select { it - listOf(it.updateTime) }

        val (sql, params) = source
            .select {
                [
                    it.userName,
                    it.age,
                    count(it.id).alias("total"),
                ]
            }
            .where { it.createTime > 0 }
            .groupBy { [it.userName, it.age] }
            .having { count(it.id) > 1 }
            .orderBy { [it.userName.asc(), it.age.asc()] }
            .build()

        assertEquals(
            "SELECT `q`.`userName`, `q`.`age`, COUNT(`q`.`id`) AS total FROM (SELECT `id`, `user_name` AS `userName`, `age`, `create_time` AS `createTime` FROM `tb_source_binding_user`) AS `q` WHERE `q`.`createTime` > :createTimeMin GROUP BY `q`.`userName`, `q`.`age` HAVING COUNT(`q`.`id`) > :countMin ORDER BY `q`.`userName` ASC, `q`.`age` ASC",
            sql
        )
        assertEquals(mapOf("createTimeMin" to 0, "countMin" to 1), params)
    }
}

@Table(name = "tb_source_binding_user")
internal data class SourceBindingUser(
    @PrimaryKey
    var id: Int? = null,
    var userName: String? = null,
    var age: Int? = null,
    var createTime: Int? = null,
    var updateTime: Int? = null,
) : KPojo
