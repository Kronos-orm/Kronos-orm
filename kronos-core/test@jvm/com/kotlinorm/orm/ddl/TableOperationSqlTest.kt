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

package com.kotlinorm.orm.ddl

import com.kotlinorm.Kronos
import com.kotlinorm.beans.subquery.SubqueryOrderArchive
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.statement.SqlDdlStatement
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TableOperationSqlTest : MysqlTestBase() {

    @Test
    fun explicitAlterationsRespectMappedNamesAndOrder() {
        val plan = Kronos.dataSource.schema.alterTable<SubqueryOrderArchive> {
            addColumn(SubqueryOrderArchive::userId)
            dropColumn(SubqueryOrderArchive::status)
        }
        val sql = plan.toSql()
        assertEquals(2, sql.size)
        assertTrue(sql.first().startsWith("ALTER TABLE `tb_subquery_order_archive` ADD COLUMN `user_id`"), sql.first())
        assertEquals("ALTER TABLE `tb_subquery_order_archive` DROP COLUMN `status`", sql.last())
        assertEquals(sql, plan.toSql())
    }

    @Test
    fun explicitAlterationsRejectUnsafePlans() {
        val schema = Kronos.dataSource.schema
        assertFailsWith<IllegalArgumentException> { schema.alterTable<SubqueryOrderArchive> {} }
        assertFailsWith<IllegalArgumentException> {
            schema.alterTable(SubqueryOrderArchive()) { dropColumn(SubqueryOrderArchive::id) }
        }
        assertFailsWith<IllegalArgumentException> {
            schema.alterTable<SubqueryOrderArchive> {
                addColumn(SubqueryOrderArchive::status)
                modifyColumn(SubqueryOrderArchive::status)
            }
        }
    }

    @Test
    fun `drop table task renders syntax statement metadata`() {
        val (sql, params, tasks) = Kronos.dataSource.schema.buildDropTableTask("tb_archive")

        assertEquals("DROP TABLE IF EXISTS `tb_archive`", sql)
        assertEquals(emptyMap(), params)

        val statement = assertIs<SqlDdlStatement.DropTable>(tasks.single().statement)
        assertEquals(SqlIdentifier.of("tb_archive"), statement.tableName)
        assertEquals(true, statement.ifExists)
    }

    @Test
    fun `truncate table task renders syntax statement metadata`() {
        val task = Kronos.dataSource.schema.buildTruncateTableTask("tb_archive", restartIdentity = false)
        val atomic = task.atomicTasks.single()

        assertEquals("TRUNCATE TABLE `tb_archive`", atomic.sql)
        assertEquals(emptyMap(), atomic.paramMap)
        assertEquals(
            SqlDmlStatement.Truncate(SqlTable.Ident("tb_archive"), restartIdentity = false),
            atomic.statement
        )
    }
}
