/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SelectPlannerSnapshotTest : MysqlTestBase() {
    /**
     * A patch can replace a value with null without moving the key. Later changes to the
     * clause must not affect the plan, but copying a bound object would break custom codecs.
     */
    @Test
    fun patchOrderAndValueIdentitySurviveReplanning() {
        val query = SubqueryUser().map()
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

    /** A database name containing a literal dot remains one part. Both plans retain the alias. */
    @Test
    fun qualificationPreservesIdentifierBoundaries() {
        val query = SubqueryUser().map()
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
        val query = SubqueryUser().map()
        val source = SubqueryUser().map()
        val order = SubqueryUser().map()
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
