/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class SelectCallbackScopeTest : MysqlTestBase() {
    /**
     * Each predicate has a fresh parameter map. Both clauses contribute to the
     * same outer namespace, so HAVING must rename its key without replacing WHERE.
     */
    @Test
    fun singleColumnGroupingKeepsBothPredicates() {
        val clause = SubqueryUser().map { [it.id] }
            .where { it.id == 1 }
            .groupBy { [it.id] }
            .having { it.id == 2 }
            .sortedByDescending { it.id }
        val plan = clause.toSqlQueryPlan()
        val query = plan.query as SqlQuery.Select

        // Verify both expression slots as well as the parameter values.
        assertEquals(1, query.select.size)
        assertNotNull(query.where)
        assertNotNull(query.having)
        assertEquals(mapOf<String, Any?>("id" to 1, "id@1" to 2), plan.parameters)
        assertEquals(SqlOrdering.Desc, query.orderBy.single().ordering)
    }

    /** Default WHERE reads the captured source, while missing HAVING remains an error. */
    @Test
    fun omittedPredicatesKeepDistinctSemantics() {
        val source = SubqueryUser(id = 3)
        val clause = source.map()
        source.id = 9
        assertFailsWith<EmptyFieldsException> { clause.having() }
        clause.where()
        assertEquals(3, clause.toSqlQueryPlan().parameters["id"])
    }
}
