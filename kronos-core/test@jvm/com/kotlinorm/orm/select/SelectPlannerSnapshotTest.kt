/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.pagination.toCursor
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SelectPlannerSnapshotTest : MysqlTestBase() {
    /**
     * A patch can replace a value with null without moving the key. Later changes to the
     * clause must not affect the plan, but copying a bound object would break custom codecs.
     */
    @Test
    fun patchOrderAndValueIdentitySurviveReplanning() {
        val query = SubqueryUser().select()
        val context = query.context
        val payload = mutableListOf(1)
        context.parameterValues["id"] = 1
        context.parameterValues["payload"] = payload
        context.patchValues["id"] = null
        context.patchValues["tail"] = true
        context.parameterFields["id"] = context.allColumns.first { it.name == "id" }
        val snapshot = query.toSqlQueryPlan()

        // Both maps are owned by the plan, independent of the next build.
        context.patchValues.clear()
        context.parameterFields.clear()
        assertEquals(1, query.toSqlQueryPlan().parameters["id"])
        assertEquals(listOf("id", "payload", "tail"), snapshot.parameters.keys.toList())
        assertEquals(null, snapshot.parameters["id"])
        assertSame(payload, snapshot.parameters["payload"])
        assertEquals("id", snapshot.parameterFields["id"]?.name)
    }

    /**
     * Capture both ends of an unpatched range. The first bound is explicitly NULL,
     * and the same mutable object must remain available to the eventual codec.
     * Clearing the source must not change the snapshot or its iteration order.
     */
    @Test
    fun twoParametersRetainNullAndFieldIdentity() {
        val query = SubqueryUser().select()
        val context = query.context
        val field = context.allColumns.first { it.name == "id" }
        val payload = mutableListOf(2)
        context.parameterValues.putAll(linkedMapOf("id" to null, "id@1" to payload))
        context.parameterFields.putAll(linkedMapOf("id" to field, "id@1" to field))
        val plan = query.toSqlQueryPlan()

        // A retained builder entry would observe this replacement before the clear.
        context.parameterValues["id"] = 1
        context.parameterValues.clear()
        context.parameterFields.clear()
        assertTrue(plan.parameters.containsKey("id"))
        assertEquals(null, plan.parameters["id"])
        assertSame(payload, plan.parameters["id@1"])
        assertEquals(listOf("id", "id@1"), plan.parameters.keys.toList())
        assertEquals(listOf("id", "id@1"), plan.parameterFields.keys.toList())
        assertSame(field, plan.parameterFields["id@1"])
    }

    /**
     * A cursor may add a third binding after the range snapshot. Neither the cursor
     * nor the later patch may leak into the preceding plan or the builder's range.
     */
    @Test
    fun cursorExtendsARangeWithoutTouchingTheOriginal() {
        val query = SubqueryUser().select().orderBy { it.id }
        val context = query.context
        val field = context.allColumns.first { it.name == "id" }
        context.parameterValues.putAll(linkedMapOf("lower" to 1, "upper" to 9))
        context.parameterFields.putAll(linkedMapOf("lower" to field, "upper" to field))
        context.cursorSpec = CursorSpec(mapOf("id" to 3).toCursor(), 2)
        val first = query.toSqlQueryPlan()
        // Subsequent plans have their own writable maps, even if no patch existed earlier.
        context.patchValues["upper"] = 8
        assertEquals(8, query.toSqlQueryPlan().parameters["upper"])
        assertEquals(listOf("lower", "upper", "cursor_id"), first.parameters.keys.toList())
        assertEquals(9, first.parameters["upper"])
        assertEquals("id", first.parameterFields.getValue("cursor_id").name)
        assertEquals(listOf("lower", "upper"), context.parameterValues.keys.toList())
    }

    /** A single grouped aggregate key stays structurally equal across planner materialization. */
    @Test
    fun singleGroupKeyKeepsItsExpressionInThePlannedAst() {
        val query = SubqueryUser().select { [it.id] }.groupBy { [it.id] }

        val first = query.toSqlQueryPlan().query as SqlQuery.Select
        val second = query.toSqlQueryPlan().query as SqlQuery.Select

        assertEquals(first.groupBy, second.groupBy)
        assertEquals(1, first.groupBy?.items?.size)
        assertTrue(first.groupBy?.items?.single() is SqlGroupingItem.Expr)
    }

    /** Replanning one immutable order shape reuses its predicate while rebinding each token value. */
    @Test
    fun cursorPredicateIsBuiltOncePerPlannerAndValuesAreRebound() {
        val query = SubqueryUser().select().orderBy { it.id }
        val context = query.context
        context.cursorSpec = CursorSpec(mapOf("id" to 3).toCursor(), 10)
        val first = query.toSqlQueryPlan()
        context.cursorSpec = CursorSpec(mapOf("id" to 8).toCursor(), 10)
        val second = query.toSqlQueryPlan()

        val firstWhere = (first.query as SqlQuery.Select).where
        val secondWhere = (second.query as SqlQuery.Select).where
        assertSame(firstWhere, secondWhere)
        assertEquals(3, first.parameters["cursor_id"])
        assertEquals(8, second.parameters["cursor_id"])
        assertEquals("id", first.parameterFields.getValue("cursor_id").name)
        assertEquals("id", second.parameterFields.getValue("cursor_id").name)
        assertTrue(firstWhere is SqlExpr.Binary)
    }

    /** A database name containing a literal dot remains one part. Both plans retain the alias. */
    @Test
    fun qualificationPreservesIdentifierBoundaries() {
        val query = SubqueryUser().select()
        query.context.sourceTableAlias = "u"
        val plain = (query.toSqlQuery() as SqlQuery.Select).from.single() as SqlTable.Ident
        query.context.databaseName = "db.with.dots"
        val qualified = (query.toSqlQuery() as SqlQuery.Select).from.single() as SqlTable.Ident
        assertEquals(listOf("tb_subquery_user"), plain.identifier.parts)
        assertEquals("u", plain.alias?.alias)
        assertEquals(listOf("db.with.dots", "tb_subquery_user"), qualified.identifier.parts)
        assertEquals("db.with.dots.tb_subquery_user", qualified.name)
        assertEquals(plain.alias, qualified.alias)
    }

    /**
     * A nested query may reserve a high suffix before an ordering subquery reuses
     * the outer name. The latter must advance the same counter, even on a second build.
     */
    @Test
    fun derivedAndOrderingQueriesShareOneCounterPerPlan() {
        val query = SubqueryUser().select()
        val source = SubqueryUser().select()
        val order = SubqueryUser().select()
        query.context.parameterValues["id"] = 10
        source.context.parameterValues["id@4"] = 20
        order.context.parameterValues["id"] = 30
        query.context.sourceQuery = source
        query.context.sourceTableAlias = "q"
        query.context.orderByItems = listOf(SelectOrderItem.SelectableItem(order, SqlOrdering.Asc))

        // Materialization writes only to this call's binding namespace.
        val expected = mapOf<String, Any?>("id" to 10, "id@4" to 20, "id@5" to 30)
        assertEquals(expected, query.toSqlQueryPlan().parameters)
        assertEquals(expected, query.toSqlQueryPlan().parameters)
        assertEquals(listOf("id"), query.context.parameterValues.keys.toList())
    }
}
