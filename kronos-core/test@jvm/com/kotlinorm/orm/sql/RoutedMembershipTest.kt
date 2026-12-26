/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.sql

import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.functions.compiledFieldMembership
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Exercise compiled membership, physical routing, SQL rendering and delayed JDBC binding together. */
class RoutedMembershipTest : MysqlTestBase() {
    /** The nullable helper can receive an absent collection even though Kotlin's in operator cannot. */
    private fun optional(scores: List<Int?>?) = TestUser().select { [it.id] }.cascade(false).apply {
        context.logicDeleteStrategy = null
        val field = context.allColumns.single { it.name == "score" }
        val scope = KTableForCondition<TestUser>(context.sourceBinding)
        scope.addCondition(compiledFieldMembership(scope, "optionalScores", field, scores, false))
        context.capturePredicate(scope, forHaving = false)
    }.build(SampleMysqlJdbcWrapper()).atomicTask

    /**
     * A missing collection omits the predicate, an empty one matches no rows and a
     * collection containing SQL NULL still binds a real placeholder. Delay all reads
     * until the same compiled site has switched through each of these shapes.
     */
    @Test
    fun absentEmptyAndNullElementsStayDistinct() {
        val inputs = listOf<List<Int?>?>(
            null, listOf(1), emptyList(), listOf(null, 3, null), null, listOf(5, 5)
        )
        val tasks = inputs.map { optional(it) }
        tasks.zip(inputs).forEach { (task, input) ->
            val predicate = (task.statement as SqlQuery.Select).where
            when {
                input == null -> assertNull(predicate)
                input.isEmpty() -> assertEquals(SqlExpr.BooleanLiteral(false), predicate)
                else -> assertIs<SqlExpr.In>(predicate)
            }
            val row = task.parsed()
            assertEquals(input.orEmpty(), row.jdbcValuesForExecution().toList())
            assertEquals(List(input.orEmpty().size) { "scoreList" }, row.jdbcNamesForExecution())
        }
    }

    /** Use one FIR call site while both the physical table and active-row policy change. */
    private fun routed(
        table: String,
        scores: List<Int?>,
        marker: String?,
        wrapper: KronosDataSourceWrapper
    ) = TestUser().apply { __tableName = table }
        .select { [it.id] }.where { it.score in scores }.cascade(false).apply {
            context.logicDeleteStrategy = marker?.let { KronosCommonStrategy(true, Field(it, it)) }
        }.build(wrapper).atomicTask

    /**
     * The two table names hash to the same physical query bucket. Replacing one query
     * must leave both its SQL and its pending null bindings valid after a later lookup.
     */
    @Test
    fun evictionKeepsPendingRowsAndCurrentStrategySeparate() {
        val mysql = SampleMysqlJdbcWrapper()
        val first = routed("tenant_Aa", listOf(1, null), "hidden", mysql)
        val warm = routed("tenant_Aa", listOf(2), "hidden", mysql)
        assertSame(first.statement, warm.statement)
        val other = routed("tenant_BB", listOf(3, 4, 5), "hidden", mysql)
        val restored = routed("tenant_Aa", listOf(6), "hidden", mysql)
        assertNotSame(first.statement, restored.statement)
        assertEquals(first.sql, restored.sql)
        assertTrue("tenant_BB" in other.sql && "tenant_Aa" !in other.sql, other.sql)

        // Changing just the policy must invalidate the cached active-row predicate.
        val renamed = routed("tenant_Aa", listOf(7), "archived", mysql)
        val visible = routed("tenant_Aa", listOf(8), null, mysql)
        assertTrue("archived" in renamed.sql && "hidden" !in renamed.sql, renamed.sql)
        assertFalse("hidden" in visible.sql || "archived" in visible.sql || "deleted" in visible.sql)
        assertEquals(listOf(1, null), first.parsed().jdbcValuesForExecution().toList())
        assertEquals(listOf(3, 4, 5), other.parsed().jdbcValuesForExecution().toList())
        assertEquals(listOf(6), restored.parsed().jdbcValuesForExecution().toList())
    }

    /**
     * Two readers per dialect share a routed SQL string but expand different widths.
     * Synchronize after parsing to ensure the cached layout can be replaced before either
     * reader obtains its values. The other dialect uses a colliding physical table name.
     */
    @Test
    fun concurrentWidthsRemainLocalAfterAnotherTenantRenders() {
        val workers = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        try {
            val jobs = (0..3).map { worker ->
                workers.submit {
                    val mysql = worker < 2
                    val wrapper: KronosDataSourceWrapper =
                        if (mysql) SampleMysqlJdbcWrapper() else SamplePostgresJdbcWrapper()
                    val table = if (mysql) "tenant_Aa" else "tenant_BB"
                    val quoted = if (mysql) "`$table`" else "\"$table\""
                    val widths = listOf(1, 10, 100, 257)
                    for (round in widths.indices) {
                        val width = widths[(worker + round) % widths.size]
                        val scores = List(width) { if (it == 1) null else worker * 1000 + it }
                        val task = routed(table, scores, "hidden", wrapper)
                        val row = task.parsed()
                        barrier.await(15, TimeUnit.SECONDS)
                        assertTrue("FROM $quoted" in row.jdbcSql, row.jdbcSql)
                        assertEquals(width, row.jdbcSql.count { it == '?' })
                        assertEquals(scores, row.jdbcValuesForExecution().toList())
                        val parameter = task.paramMap.keys.single()
                        assertEquals(List(width) { parameter }, row.jdbcNamesForExecution())
                    }
                }
            }
            jobs.forEach { it.get(45, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
    }
}
