/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.table.SqlJoinType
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
            innerJoin { a.id == b.id }.select { [a.name, b.id] }
        }.context
        val left = SourceQualifierSnapshot(first, "old")
        val right = SourceQualifierSnapshot(second, "old")
        val expr = SqlExpr.Column("old", "id")
        val snapshot = JoinConditionSnapshot(
            expr,
            emptyMap(),
            emptyMap(),
            com.kotlinorm.beans.dsl.SqlSlotBindings(),
            listOf(left, right, left)
        )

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
            innerJoin { a.id == b.userId }.select { [a.name, b.status] }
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
        val users = SubqueryUser().select()
        val orders = SubqueryOrder().select()
        val context = users.join(orders) { a, b ->
            innerJoin { a.id == b.userId }.select { [a.name, b.status] }
        }.context
        assertEquals(listOf("q", "q_2"), context.state.sources.map { context.derivedAliasFor(it) })
    }

    /**
     * Both sources declare id and name, but the right name has a different physical
     * label. Preserve the last-source, column-over-property and explicit-parameter
     * precedence rules independently, including when the query is rendered again.
     */
    @Test
    fun physicalLabelsAndExplicitBindingsTakePrecedence() {
        val root = SourceIdentityCustomer()
        val label = RequiredJoinedLabel(1, "example")
        val context = root.join(label) { a, b ->
            innerJoin { a.id == b.id }.select { [a.name] }
        }.context
        val leftName = context.metadataFor(root).allColumns.single { it.name == "name" }
        val rightName = context.metadataFor(label).allColumns.single { it.name == "name" }
        val rightId = context.metadataFor(label).allColumns.single { it.name == "id" }
        val plain = context.bindingFields(emptyMap())
        // The right property named "name" must not shadow an existing physical name.
        assertSame(leftName, plain["name"])
        assertSame(rightName, plain["required_label"])
        assertSame(rightId, plain["id"])
        val overridden = context.bindingFields(mapOf("name" to rightName, "name@1" to leftName))
        assertSame(rightName, overridden["name"])
        assertSame(leftName, overridden["name@1"])
        assertSame(leftName, plain["name"])
    }

    /**
     * A nested query may assign an alias after two branches have been built from
     * the same source rows. Sharing leaf order must not share mutable frame state.
     */
    @Test
    fun lateAliasStaysLocalToTheBranchThatCapturedIt() {
        val user = SubqueryUser()
        val state = tableJoinState(user, SubqueryOrder())
        val first = state.append(SqlJoinType.Cross, null)
        val second = state.append(SqlJoinType.Cross, null)
        // Only the first branch observes the correlation with the inner user.
        first.withSourceScope {
            SourceIdentityScope.withFrame(SourceIdentityScope.frame(listOf(SubqueryUser()))) {
                SourceIdentityScope.resolveTableName(user, user.__tableName)
            }
        }
        assertNotEquals(user.__tableName, first.qualifierFor(user))
        assertEquals(user.__tableName, second.qualifierFor(user))
        assertEquals(user.__tableName, state.qualifierFor(user))
    }
}
