/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.subquery.SubqueryIdentityArchive
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryOrderArchive
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.orm.pagination.CursorNullableUniqueUser
import com.kotlinorm.orm.pagination.StableCompositeKeyRow
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testfixtures.cascade.onetoone.Car
import com.kotlinorm.testfixtures.cascade.onetoone.CarDetails
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JoinProjectionCompositionTest : MysqlTestBase() {
    private fun SqlQuery.joinRoot() = assertIs<SqlTable.Join>(assertIs<SqlQuery.Select>(this).from.single())

    private fun ordersWithArchives() = SubqueryOrder().join(SubqueryOrderArchive()) { order, archive ->
        innerJoin { order.id == archive.id }
    }

    /**
     * Keep the tree structure independent of which side supplies a filtered query.
     * Flattening either nested join would change the meaning of its outer join.
     * The materialized derived operand must keep its filter parameter in either position.
     */
    @Test
    fun `a derived table can appear on either side of a nested join`() {
        val users = SubqueryUser().select().where { it.id == 12 }
        val orders = ordersWithArchives()
        val usersFirst = users.join(orders) { user, order, archive ->
            leftJoin { user.id == order.userId }.select { [user.name, archive.status] }
        }
        val ordersFirst = orders.join(users) { order, archive, user ->
            leftJoin { order.userId == user.id }.select { [archive.status, user.name] }
        }

        // Check the two actual join trees before rendering and materializing their parameters.
        val left = usersFirst.toSqlQuery().joinRoot()
        val right = ordersFirst.toSqlQuery().joinRoot()
        assertIs<SqlTable.Subquery>(left.left)
        assertIs<SqlTable.Subquery>(right.right)
        assertEquals(SqlJoinType.Inner, assertIs<SqlTable.Join>(left.right).joinType)
        assertEquals(SqlJoinType.Inner, assertIs<SqlTable.Join>(right.left).joinType)
        assertEquals(mapOf("id" to 12), usersFirst.build().atomicTask.paramMap)
        assertEquals(mapOf("id" to 12), ordersFirst.build().atomicTask.paramMap)
    }

    @Test
    fun `two complete join trees retain both child join types`() {
        val users = SubqueryUser().join(SubqueryIdentityArchive()) { user, identity ->
            leftJoin { user.id == identity.userId }
        }
        val root = users.join(ordersWithArchives()) { user, identity, order, archive ->
            innerJoin { user.id == order.userId }.select { [identity.id, archive.status] }
        }.toSqlQuery().joinRoot()
        assertEquals(SqlJoinType.Left, assertIs<SqlTable.Join>(root.left).joinType)
        assertEquals(SqlJoinType.Inner, assertIs<SqlTable.Join>(root.right).joinType)
    }

    /**
     * Both child queries bind a parameter named id. The parent must keep two
     * derived sources and give each parameter an independent slot in the final SQL.
     */
    @Test
    fun `two filtered derived tables keep their independent bind values`() {
        val users = SubqueryUser().select().where { it.id == 6 }
        val orders = SubqueryOrder().select().where { it.id == 7 }
        val query = users.join(orders) { user, order ->
            innerJoin { user.id == order.userId }.select { [user.name, order.status] }
        }
        val tree = query.toSqlQuery().joinRoot()
        assertIs<SqlTable.Subquery>(tree.left)
        assertIs<SqlTable.Subquery>(tree.right)
        // Colliding source names must not overwrite either bound value.
        assertEquals(setOf(6, 7), query.build().atomicTask.paramMap.values.toSet())
    }

    @Test
    fun `derived user projection joins a physical order table without losing its filter`() {
        val users = SubqueryUser().select().where { it.id == 5 }
        val query = users.join(SubqueryOrder()) { user, order ->
            leftJoin { user.id == order.userId }.select { [user.name, order.status] }
        }
        val root = query.toSqlQuery().joinRoot()
        assertIs<SqlTable.Subquery>(root.left)
        assertIs<SqlTable.Ident>(root.right)
        assertEquals(mapOf("id" to 5), query.build().atomicTask.paramMap)
    }

    /**
     * A relation selected through a join is a result property. The only physical
     * column needed to hydrate the related car is its local key, whether that key
     * was requested explicitly or added by projection planning.
     */
    @Test
    fun `joined cascade adds its local key exactly once`() {
        val details = CarDetails()
        val context = details.join(Car()) { row, car -> leftJoin { row.carId == car.id }.select() }.context
        val relation = details.__columns.single { it.name == "car" }
        val key = details.__columns.single { it.name == "carId" }
        val item = KTableForSelect.ProjectionItem.FieldItem(relation)
        context.registerProjectionItems(listOf(item), listOf(relation))
        assertEquals(listOf("car", "carId"), context.selectedFields.map { it.name })

        // Selecting the key alongside the relation must not create a second hidden field.
        val keyItem = KTableForSelect.ProjectionItem.FieldItem(key)
        context.registerProjectionItems(listOf(item, keyItem), listOf(relation, key))
        assertEquals(2, context.projectionItems.size)
        assertEquals(key, context.selectedFieldsByOutputName["carId"])
    }

    @Test
    fun `reverse cascade discovers the owner id through the related model`() {
        val car = Car()
        val context = car.join(CarDetails()) { row, details -> leftJoin { row.id == details.carId }.select() }.context
        val relation = car.__columns.single { it.name == "details" }
        context.registerProjectionItems(listOf(KTableForSelect.ProjectionItem.FieldItem(relation)), listOf(relation))
        assertEquals(listOf("details", "id"), context.selectedFields.map { it.name })
        assertEquals("tb_car", context.selectedFieldsByOutputName.getValue("id").tableName)
    }

    /**
     * Rebind a physical name to its published label inside both sides of an IN
     * predicate, leaving references to the local source and nested SELECT untouched.
     * The projection API accepts expressions built outside the DSL callback.
     */
    @Test
    fun `derived membership compares output labels without rewriting the nested query`() {
        val query = SubqueryUser().join(SubqueryOrder().select()) { user, order ->
            innerJoin { user.id == order.userId }.select()
        }
        val tree = query.toSqlQuery().joinRoot()
        val alias = requireNotNull(assertIs<SqlTable.Subquery>(tree.right).alias).alias
        val key = SqlExpr.Column(alias, "user_id")
        val owner = SqlExpr.Column(alias, "userId")
        val status = SqlExpr.Column(columnName = "status")
        val current = SqlExpr.Column("tb_subquery_user", "id")
        val nested = SqlInRightOperand.Subquery(SubqueryOrder().select { it.userId }.toSqlQuery())

        // One operand list contains both an unqualified unique name and a physical key.
        val values = SqlExpr.In(current, SqlInRightOperand.Values(listOf(key, status)))
        val lookup = SqlExpr.In(key, nested)
        val items = listOf(values, lookup).map { KTableForSelect.ProjectionItem.SelectItemValue(SqlSelectItem.Expr(it)) }
        query.context.registerProjectionItems(items, emptyList())
        val result = assertIs<SqlQuery.Select>(query.toSqlQuery()).select.map { assertIs<SqlSelectItem.Expr>(it).expr }
        val boundValues = SqlInRightOperand.Values(listOf(owner, SqlExpr.Column(alias, "status")))
        assertEquals(listOf(SqlExpr.In(current, boundValues), SqlExpr.In(owner, nested)), result)
    }

    /**
     * Apply a database override after building a projection. The wildcard, selected
     * expression and source metadata must all keep the same two-part SQL identifier.
     * The unqualified wildcard must continue to refer to all joined tables.
     */
    @Test
    fun `database routing updates source metadata and qualified wildcards together`() {
        val users = SubqueryUser()
        val query = users.join(SubqueryOrder()) { user, order -> innerJoin { user.id == order.userId }.select() }
        val table = users.__tableName
        val key = SqlExpr.Column(table, "id")
        val metadata = SqlSelectItemAliasMetadata(
            "owner", key, SqlSelectItemSourceScope.Source, SqlSelectItemSource(table, "id")
        )
        val projection = listOf(SqlSelectItem.Asterisk(), SqlSelectItem.Asterisk(table), SqlSelectItem.Expr(key, "owner", metadata))
        query.context.registerProjectionItems(projection.map { KTableForSelect.ProjectionItem.SelectItemValue(it) }, emptyList())

        // The database is a separate identifier segment, not part of the table name.
        val result = assertIs<SqlQuery.Select>(query.db(users to "tenant").toSqlQuery()).select
        val qualifier = SqlIdentifier.of("tenant", table)
        assertEquals(SqlSelectItem.Asterisk(), result[0])
        assertEquals(qualifier, assertIs<SqlSelectItem.Asterisk>(result[1]).qualifier)
        val item = assertIs<SqlSelectItem.Expr>(result[2])
        assertEquals(qualifier, assertIs<SqlExpr.Column>(item.expr).qualifier)
        assertEquals(item.expr, item.metadata?.expression)
        assertEquals(qualifier, item.metadata?.source?.qualifier)
    }

    /** Reversing the two same-named fields must invalidate a warm projection in both directions. */
    @Test
    fun joinOutputIdentityIncludesSourceAndPosition() {
        val users = SubqueryUser()
        val orders = SubqueryOrder()
        val byUser = users.join(orders) { user, order ->
            innerJoin { user.id == order.userId }.select { [user.id, order.id.alias("otherId")] }
        }
        val byOrder = users.join(orders) { user, order ->
            innerJoin { user.id == order.userId }.select { [order.id, user.id.alias("otherId")] }
        }

        // The labels stay fixed, so only source identity can invalidate the old column order.
        fun sources(query: SqlQuery): List<String?> = assertIs<SqlQuery.Select>(query).select.mapIndexed { position, item ->
            val column = assertIs<SqlSelectItem.Expr>(item)
            assertEquals(if (position == 0) "id" else "otherId", column.metadata?.outputName)
            assertEquals(assertIs<SqlExpr.Column>(column.expr).tableName, column.metadata?.source?.tableName)
            column.metadata?.source?.tableName
        }
        val expected = listOf(users.__tableName, orders.__tableName)
        assertEquals(expected, sources(byUser.toSqlQuery()))
        assertEquals(expected.reversed(), sources(byOrder.toSqlQuery()))
        assertEquals(expected, sources(byUser.toSqlQuery()))
    }

    /**
     * A cursor spanning a primary key and a composite unique key must carry every
     * missing component exactly once. A second index containing a nullable column
     * cannot establish row identity even when its first column was explicitly ordered.
     */
    @Test
    fun `cursor completes the non-null composite join key without changing the original sort`() {
        val query = SubqueryUser().join(StableCompositeKeyRow()) { user, account ->
            innerJoin { user.id == account.tenantId }
                .select { user.name }
                .orderBy { account.tenantId }
        }
        // Warm the ordinary projection first. A hit on the plain query must not drop
        // hidden cursor columns or place them in front of the visible result.
        val warm = assertIs<SqlQuery.Select>(query.toSqlQuery())
        val statement = assertIs<SqlQuery.Select>(query.cursor(3).toSqlQuery())
        assertEquals(warm.select.single(), statement.select.first())
        for (hidden in statement.select.drop(1)) {
            assertEquals(false, assertIs<SqlSelectItem.Expr>(hidden).metadata?.userReferenceable)
        }
        val ordered = statement.orderBy.map { assertIs<SqlExpr.Column>(it.expr).columnName }
        assertEquals(listOf("tenant_id", "id", "external_code"), ordered)

        // The cursor planner owns its appended order and hidden result labels.
        val original = assertIs<SqlQuery.Select>(query.toSqlQuery())
        assertEquals(1, original.orderBy.size)
        assertEquals(1, original.select.size)
        assertEquals(4, statement.select.size)
    }

    @Test
    fun `nullable unique keys cannot make a joined cursor stable`() {
        val query = SubqueryUser().join(CursorNullableUniqueUser()) { user, other ->
            innerJoin { user.id == other.score }.select { user.name }.orderBy { user.id }
        }
        val error = assertFailsWith<IllegalArgumentException> { query.cursor(4) }
        assertTrue("cursor_nullable_unique_user" in error.message.orEmpty())
        assertEquals(1, assertIs<SqlQuery.Select>(query.toSqlQuery()).orderBy.size)
    }
}
