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

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.statement.SqlSetOperator
import com.kotlinorm.syntax.statement.SqlWithItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Verify source binding before rendering, including shapes not expressible as entity literals. */
class InsertRowsTest {
    private val target = Field("user_id", "userId", KColumnType.INT)
    private val source = SqlQuery.Select(select = listOf(SqlSelectItem.Asterisk()))
    private val parameter = SqlExpr.Parameter(SqlParameter.Named("id"))

    /** Extract a single rewritten cell, keeping dialect casts visible to each assertion. */
    private fun SqlQuery.cell(): SqlExpr {
        val item = assertIs<SqlQuery.Select>(this).select.single()
        return assertIs<SqlSelectItem.Expr>(item).expr
    }

    private fun SqlQuery.expand(value: SqlExpr, db: DBType = DBType.Mysql): SqlExpr =
        expandInsertRows(listOf(listOf(value)), listOf(target), db).cell()

    @Test
    fun onlyFirstH2BranchCastsTheBoundValue() {
        val row = listOf(parameter)
        val query = source.expandInsertRows(listOf(row, row), listOf(target), DBType.H2)
        val union = assertIs<SqlQuery.Set>(query)
        assertEquals(parameter, assertIs<SqlExpr.Cast>(union.left.cell()).expr)
        assertEquals(parameter, union.right.cell())
    }

    @Test
    fun nullNeedsAnExplicitTypeOnH2AndPostgresButPostgresParametersDoNot() {
        for (db in listOf(DBType.H2, DBType.Postgres)) {
            val cast = assertIs<SqlExpr.Cast>(source.expand(SqlExpr.NullLiteral, db))
            assertSame(SqlExpr.NullLiteral, cast.expr)
        }
        assertEquals(parameter, source.expand(parameter, DBType.Postgres))
        assertEquals(SqlExpr.NullLiteral, source.expand(SqlExpr.NullLiteral))
        assertEquals(SqlExpr.Column("kronos_insert_source", "id"), source.expand(SqlExpr.Column("t", "id"), DBType.H2))
    }

    /**
     * A CTE wrapping a set operation exposes the first branch's labels. Physical names and
     * Kotlin aliases must resolve identically, while names unique to the right branch must fail.
     */
    @Test
    fun cteAndUnionExposeOnlyFirstBranchNames() {
        val column = SqlExpr.Column("u", "user_id")
        val metadata = SqlSelectItemAliasMetadata("userId", column, SqlSelectItemSourceScope.Source)
        val left = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(column, "uid", metadata)))
        val right = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(column, "other")))
        val union = SqlQuery.Set(left, SqlSetOperator.Union(), right)
        val query = SqlQuery.With(withItems = listOf(SqlWithItem("users", query = source)), query = union)
        // Verify the qualifier and output label together so no base-table name leaks through.
        for (key in listOf("user_id", "uid", "userId")) {
            assertEquals(SqlExpr.Column("kronos_insert_source", "uid"), query.expand(SqlExpr.Column("u", key)))
        }
        val failure = assertFailsWith<IllegalArgumentException> { query.expand(SqlExpr.Column("u", "other")) }
        assertTrue(failure.message.orEmpty().contains("other"))
    }

    /**
     * The explicit output name shadows the second field's physical name. A scalar
     * subquery owns its own table scope and must keep its original qualifiers.
     */
    @Test
    fun explicitLabelWinsOverLaterPhysicalNameAndSubqueriesKeepTheirScope() {
        val query = SqlQuery.Select(select = listOf(
            SqlSelectItem.Expr(SqlExpr.Column("t", "id"), "code"),
            SqlSelectItem.Expr(SqlExpr.Column("t", "code"), "original"),
            SqlSelectItem.Expr(SqlExpr.StringLiteral("constant"))
        ))
        assertEquals(SqlExpr.Column("kronos_insert_source", "code"), query.expand(SqlExpr.Column("t", "code")))
        val scalar = SqlExpr.Subquery(SqlQuery.Select(select = listOf(SqlSelectItem.Expr(SqlExpr.Column("t", "id")))))
        assertEquals(scalar, query.expand(scalar))
    }

    @Test
    fun unnamedValuesCannotActAsAMappedSource() {
        val query = SqlQuery.Values(listOf(listOf(parameter)))
        assertFailsWith<IllegalStateException> { query.expand(SqlExpr.Column("t", "id")) }
    }
}
