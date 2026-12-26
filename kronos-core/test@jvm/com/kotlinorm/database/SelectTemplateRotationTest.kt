/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class SelectTemplateRotationTest {
    private val id = SqlExpr.Column(columnName = "id")
    private val score = SqlExpr.Column(columnName = "score")
    private val value = SqlExpr.Parameter(SqlParameter.Named("value"))
    private val upper = SqlExpr.Parameter(SqlParameter.Named("upper"))
    private val members = SqlExpr.Parameter(SqlParameter.Named("members"), expandAsList = true)
    private val omitted = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(id)),
        from = listOf(SqlTable.Ident("entries"))
    )
    private val equal = omitted.copy(where = SqlExpr.Binary(score, SqlBinaryOperator.Equal, value))
    private val isNull = omitted.copy(
        where = SqlExpr.Binary(score, SqlBinaryOperator.Is(withNot = false), SqlExpr.NullLiteral)
    )
    private val isNotNull = omitted.copy(
        where = SqlExpr.Binary(score, SqlBinaryOperator.Is(withNot = true), SqlExpr.NullLiteral)
    )
    private val shapes = listOf(
        equal,
        isNull,
        omitted,
        isNotNull,
        omitted.copy(where = SqlExpr.Binary(score, SqlBinaryOperator.GreaterThan, value)),
        omitted.copy(where = SqlExpr.Between(score, value, upper)),
        equal.copy(orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Asc))),
        equal.copy(orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Desc))),
        equal.copy(orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Asc)), limit = SqlLimit.limit(10, 5)),
        omitted.copy(where = SqlExpr.In(id, SqlInRightOperand.Values(listOf(members))))
    )
    private val dialects = listOf(SqlDialect.MySql, SqlDialect.PostgreSql)

    /** Supply unused names too. A cached query must return only its own current bindings. */
    private fun inputs(seed: Int): Map<String, Any?> = mapOf(
        "upper" to seed + 7,
        "members" to List(1 + seed % 5) { seed + it },
        "value" to seed
    )

    /**
     * Count actual SQL texts before checking hits. Neither a new argument nor a different
     * list width counts as another shape. Fresh AST copies exercise structural matching
     * across both hot entries and all eight displaced entries.
     */
    @Test
    fun tenDistinctStatementsRemainWarmAcrossRotations() {
        for (dialect in dialects) {
            val cache = SelectSqlTemplates()
            val initial = shapes.map { cache.render(it, dialect, inputs(0)) }
            assertEquals(10, initial.map { it.sql }.distinct().size)

            repeat(3) { pass ->
                shapes.forEachIndexed { index, shape ->
                    val values = inputs(1 + pass * shapes.size + index)
                    val actual = cache.render(shape.copy(), dialect, values)
                    assertSame(initial[index].sql, actual.sql)
                    // Include names, values, slot metadata and expansion markers.
                    assertEquals(shape.toRenderedSql(SqlRenderContext(dialect, values)), actual)
                }
            }
        }
    }

    /**
     * SQL NULL tests and omitted filters have no placeholders. Binding a nullable
     * value to the ordinary equality template is a separate operation and must
     * retain a named entry even when its current value is null.
     */
    @Test
    fun nullPredicatesAndOmittedFiltersDoNotConsumeAnEqualityArgument() {
        val cache = SelectSqlTemplates()
        val dialect = SqlDialect.PostgreSql
        val values = mutableMapOf<String, Any?>("value" to 7)
        val original = cache.render(equal, dialect, values)
        val noArguments = listOf(isNull, omitted, isNotNull)
        val sql = noArguments.map { cache.render(it, dialect, values).sql }
        assertEquals(4, (sql + original.sql).distinct().size)

        for (next in listOf(null, 11, null, 23)) {
            values["value"] = next
            noArguments.forEachIndexed { index, shape ->
                val row = cache.render(shape, dialect, values)
                assertSame(sql[index], row.sql)
                assertEquals(emptyMap(), row.parameters)
                assertEquals(emptyList(), row.parameterNames)
            }
            val rebound = cache.render(equal, dialect, values)
            assertSame(original.sql, rebound.sql)
            assertEquals(mapOf("value" to next), rebound.parameters)
            assertEquals(listOf(next), rebound.orderedParameters)
        }
        assertEquals(mapOf("value" to 7), original.parameters)
    }

    /**
     * The eleventh distinct shape must remove the first entry only. Verify that
     * every survivor still binds fresh inputs before requesting the evicted shape.
     * A miss must regenerate the same SQL without retaining the earlier values.
     */
    @Test
    fun eleventhStatementEvictsOnlyTheOldestShape() {
        val cache = SelectSqlTemplates()
        val dialect = SqlDialect.MySql
        val first = shapes.map { cache.render(it, dialect, inputs(1)) }
        val extra = omitted.copy(select = listOf(SqlSelectItem.Expr(score)))
        val added = cache.render(extra, dialect, inputs(2))
        assertEquals(11, (first + added).map { it.sql }.distinct().size)

        for (index in 1 until shapes.size) {
            val values = inputs(index + 3)
            val survivor = cache.render(shapes[index], dialect, values)
            assertSame(first[index].sql, survivor.sql)
            assertEquals(shapes[index].toRenderedSql(SqlRenderContext(dialect, values)), survivor)
        }
        val restored = cache.render(equal, dialect, inputs(99))
        assertNotSame(first.first().sql, restored.sql)
        assertEquals(first.first().sql, restored.sql)
        assertEquals(mapOf("value" to 99), restored.parameters)
    }

    /**
     * Four workers share one cache across twenty dialect/statement combinations.
     * Interleaving may evict any entry, so assert complete per-request results
     * rather than a particular hit rate or publication order.
     */
    @Test
    fun concurrentEvictionPreservesDialectOrderAndValues() {
        val cache = SelectSqlTemplates()
        val workers = 4
        val pool = Executors.newFixedThreadPool(workers)
        val start = CyclicBarrier(workers)
        try {
            val jobs = List(workers) { worker ->
                pool.submit {
                    val dialect = dialects[worker % dialects.size]
                    start.await(30, TimeUnit.SECONDS)
                    repeat(shapes.size * 5) { step ->
                        // Different offsets create simultaneous hits and replacements.
                        val shape = shapes[(step + worker) % shapes.size]
                        val values = inputs(worker * 1000 + step)
                        val expected = shape.toRenderedSql(SqlRenderContext(dialect, values))
                        assertEquals(expected, cache.render(shape.copy(), dialect, values))
                    }
                }
            }
            jobs.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
