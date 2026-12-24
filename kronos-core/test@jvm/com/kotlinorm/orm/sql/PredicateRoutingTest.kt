/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.sql

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import com.kotlinorm.wrappers.SampleSqlServerJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PredicateRoutingTest : MysqlTestBase() {
    /**
     * Materialize a normal child query while the caller still owns its state. The child
     * must not select a tenant, and later edits to its builder must not change the parent.
     */
    @Test
    fun explicitWrapperSkipsGlobalRouteAndKeepsOriginalChild() {
        val saved = Kronos.dataSource
        try {
            Kronos.dataSource = { error("Unexpected tenant lookup during capture or explicit build") }
            val child = SubqueryOrder().select { it.userId }.where { it.status == 7 }
            val parent = SubqueryUser().select().where { it.id in child }
            child.where { it.status == 9 }
            val mysql = parent.build(SampleMysqlJdbcWrapper()).atomicTask
            val postgres = parent.build(SamplePostgresJdbcWrapper()).atomicTask
            assertEquals(listOf<Any?>(7), mysql.parsed().jdbcParamList.toList())
            assertEquals(listOf<Any?>(7), postgres.parsed().jdbcParamList.toList())
            assertTrue(mysql.sql != postgres.sql)
        } finally {
            Kronos.dataSource = saved
        }
    }

    /**
     * Rebuild the same query under two tenant routes. EXISTS captures no connector and
     * each terminal build sees the new route exactly once, including a cache hit.
     */
    @Test
    fun changingTenantIsResolvedOncePerBuild() {
        val saved = Kronos.dataSource
        try {
            var calls = 0
            Kronos.dataSource = { if (++calls == 1) SampleMysqlJdbcWrapper() else SamplePostgresJdbcWrapper() }
            val parent = SubqueryUser().select().where {
                exists(SubqueryOrder().select { it.id }.where { it.status == 1 })
            }
            assertEquals(0, calls)
            val mysql = parent.build().atomicTask
            assertEquals(1, calls)
            val postgres = parent.build().atomicTask
            assertEquals(2, calls)
            assertTrue(mysql.sql != postgres.sql)
            assertEquals(mysql.paramMap, postgres.paramMap)
        } finally {
            Kronos.dataSource = saved
        }
    }

    /** SQL Server still needs deterministic ordering when the child uses OFFSET. */
    @Test
    fun dialectSensitiveOffsetRetainsPrimaryKeyOrder() {
        val saved = Kronos.dataSource
        try {
            Kronos.dataSource = SampleSqlServerJdbcWrapper
            val child = SubqueryOrder().select { it.id }.skip(2).take(4)
            val query = KTableForCondition<KPojo>().materializePredicateQuery(child) as SqlQuery.Select
            assertEquals(1, query.orderBy.size)
        } finally {
            Kronos.dataSource = saved
        }
    }
}
