/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

@Table("reuse_parent")
internal class ReuseParent(@PrimaryKey var id: Int = 0, var name: String = "") : KPojo

@Table("reuse_child")
internal class ReuseChild(@PrimaryKey var id: Int = 0, var parentId: Int = 0, var name: String = "") : KPojo

private class ReuseCard(val id: Int, val name: String)
private class ReuseCount(val parentId: Int, val total: Long)
private class ReuseJoined(val id: Int, val name: String, val childId: Int, val parentId: Int, val childName: String)

/** Exercise the same FIR and planner boundaries as count, grouped, filtered and joined reads. */
class PhysicalQueryReuseTest : MysqlTestBase() {
    private val mysql = SampleMysqlJdbcWrapper()

    private fun countRows(start: Int, end: Int) = ReuseChild().select { count().alias("childCount") }
        .where { it.parentId >= start && it.parentId < end }.cascade(false).take(1).build(mysql).atomicTask

    private fun grouped(start: Int, end: Int) = ReuseChild().select { ReuseCount(it.parentId, count() as Long) }
        .where { it.parentId >= start && it.parentId < end }
        .groupBy { it.parentId }.orderBy { it.parentId }.build(mysql).atomicTask

    private fun page(start: Int, end: Int, offset: Int, size: Int) = ReuseParent()
        .select { ReuseCard(it.id, it.name) }.where { it.id >= start && it.id < end }
        .orderByDesc { it.id }.skip(offset).take(size).build(mysql).atomicTask

    /** COUNT and a grouped constructor projection each bind the current interval. */
    @Test
    fun countAndGroupKeepDistinctShapesAcrossCalls() {
        val count = countRows(1, 10)
        val nextCount = countRows(11, 20)
        assertSame(count.statement, nextCount.statement)
        assertEquals(listOf<Any?>(1, 10), count.paramMap.values.toList())
        assertEquals(listOf<Any?>(11, 20), nextCount.paramMap.values.toList())
        val rows = grouped(21, 30)
        val nextRows = grouped(31, 40)
        assertSame(rows.statement, nextRows.statement)
        assertNotSame(count.statement, rows.statement)
        assertEquals(listOf<Any?>(31, 40), nextRows.paramMap.values.toList())
        assertEquals(1, (rows.statement as SqlQuery.Select).groupBy?.items?.size)
    }

    /** Captured bounds do not change the query shape, but both numeric pagination literals do. */
    @Test
    fun filteredPageRebindsValuesAndKeepsBothBounds() {
        val first = page(1, 80, 10, 20)
        val next = page(101, 180, 10, 20)
        assertSame(first.statement, next.statement)
        assertEquals(listOf<Any?>(101, 180), next.paramMap.values.toList())
        val shifted = page(101, 180, 11, 20).statement as SqlQuery.Select
        val smaller = page(101, 180, 10, 5).statement as SqlQuery.Select
        assertNotSame(first.statement, shifted)
        assertNotSame(first.statement, smaller)
        assertEquals(SqlExpr.NumberLiteral("11"), shifted.limit?.offset)
        assertEquals(SqlExpr.NumberLiteral("5"), smaller.limit?.fetch?.limit)
        assertEquals(SqlOrdering.Desc, smaller.orderBy.single().ordering)
    }

    /** Share an immutable plan, never a connector, source object or parameter map, across workers. */
    @Test
    fun concurrentJoinedConstructorResolvesDuplicateNamesBySource() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..4).map { worker ->
                pool.submit<SqlQuery> {
                    val pg = SamplePostgresJdbcWrapper()
                    val start = worker * 100
                    val end = start + 50
                    val task = ReuseParent().join(ReuseChild()) { parent, child ->
                        innerJoin { parent.id == child.parentId }
                            .select { ReuseJoined(parent.id, parent.name, child.id, child.parentId, child.name) }
                            .where { parent.id >= start && parent.id < end }
                            .orderBy { [parent.id, child.id] }
                    }.build(pg).atomicTask
                    assertEquals(listOf<Any?>(start, end), task.paramMap.values.toList())
                    requireNotNull(task.statement)
                }
            }
            val queries = tasks.map { it.get(30, TimeUnit.SECONDS) }
            val first = queries.first() as SqlQuery.Select
            queries.forEach { assertSame(first, it) }
            val aliases = first.select.map { ((it as SqlSelectItem.Expr).expr as SqlExpr.Column).tableName }
            assertEquals(listOf("reuse_parent", "reuse_parent", "reuse_child", "reuse_child", "reuse_child"), aliases)
            assertEquals(2, first.orderBy.size)
        } finally {
            pool.shutdownNow()
        }
    }
}
