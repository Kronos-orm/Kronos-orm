/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.orm.select.map
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JoinQualifierResolutionTest : MysqlTestBase() {
    /**
     * A captured name may point to more than one row. Repeating the original
     * destination after a conflict must not turn it into an unambiguous name.
     */
    @Test
    fun repeatedDestinationCannotResurrectAnAmbiguousName() {
        val first = SourceIdentityCustomer()
        val second = SourceIdentityCustomer()
        val context = first.join(second) { a, b ->
            innerJoin { a.id == b.id }.map { [a.name, b.id] }
        }.context
        val left = SourceQualifierSnapshot(first, "old")
        val right = SourceQualifierSnapshot(second, "old")
        val expr = SqlExpr.Column("old", "id")
        val snapshot = JoinConditionSnapshot(expr, emptyMap(), emptyMap(), listOf(left, right, left))

        // The data-class values are equal, yet their identity aliases must differ.
        assertNotEquals(context.qualifierFor(first), context.qualifierFor(second))
        assertSame(expr, context.conditionExpression(snapshot))
        val repeated = context.conditionExpression(snapshot.copy(qualifiers = listOf(left, left)))
        assertEquals(context.qualifierFor(first), (repeated as SqlExpr.Column).tableName)
    }

    /** The latest database choice must also apply to fields captured before it was set. */
    @Test
    fun changingDatabaseRefreshesEveryDeclaredField() {
        val user = SubqueryUser()
        val order = SubqueryOrder()
        val context = user.join(order) { a, b ->
            innerJoin { a.id == b.userId }.map { [a.name, b.status] }
        }.context
        assertTrue(context.runtimeQualifierReplacements().isEmpty())
        context.setDatabase(order, "west")
        val original = context.runtimeQualifierReplacements()
        context.setDatabase(order, "east")
        assertEquals("west.${order.__tableName}", original[order.__tableName])
        assertEquals("east.${order.__tableName}", context.runtimeQualifierReplacements()[order.__tableName])
    }

    /** Derived input numbering is independent of the receiver values in the joined query. */
    @Test
    fun derivedAliasesFollowLeafOrder() {
        val users = SubqueryUser().map()
        val orders = SubqueryOrder().map()
        val context = users.join(orders) { a, b ->
            innerJoin { a.id == b.userId }.map { [a.name, b.status] }
        }.context
        assertEquals(listOf("q", "q_2"), context.state.sources.map { context.derivedAliasFor(it) })
    }
}
