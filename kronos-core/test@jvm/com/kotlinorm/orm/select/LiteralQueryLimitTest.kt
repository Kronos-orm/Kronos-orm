/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlFetch
import com.kotlinorm.syntax.limit.SqlFetchMode
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class LiteralQueryLimitTest : MysqlTestBase() {
    /** A query without earlier bounds can adopt the immutable node, including explicit zero offsets. */
    @Test
    fun acceptsUnmodifiedPageByIdentity() {
        val pages = listOf(SqlLimit.limit(0), SqlLimit.limit(7, 0), SqlLimit(offset = SqlExpr.NumberLiteral("0")))
        for (page in pages) {
            val query = SubqueryUser().select()
            assertSame(query, query.bindLiteralLimit(page, skipFirst = true))
            assertSame(page, query.context.limit)
        }
    }

    /**
     * Bounds may come from earlier user calls, not just the literals in the optimized pair.
     * Check explicit zero, offsets wider than Int, custom fetch mode and a tighter earlier cap
     * against the existing per-operation implementation, in both evaluation orders.
     */
    @Test
    fun existingBoundsMatchSequentialApplication() {
        val large = SqlExpr.NumberLiteral((Int.MAX_VALUE.toLong() + 1).toString())
        val existing = listOf(
            SqlLimit.limit(0), SqlLimit.limit(3, 0), SqlLimit.limit(14, 9),
            SqlLimit(offset = large, fetch = SqlFetch(SqlExpr.NumberLiteral("2"), mode = SqlFetchMode.WithTies))
        )
        for (previous in existing) {
            val page = SqlLimit.limit(5, 4)
            val query = SubqueryUser().select()
            query.context.limit = previous
            query.bindLiteralLimit(page, skipFirst = true)
            assertEquals(previous.skipping(4).taking(5), query.context.limit)
            query.context.limit = previous
            query.bindLiteralLimit(page, skipFirst = false)
            assertEquals(previous.taking(5).skipping(4), query.context.limit)

            // A standalone skip preserves even nonstandard fetch modes and bounds.
            query.context.limit = previous
            query.bindLiteralLimit(SqlLimit(offset = SqlExpr.NumberLiteral("4")), skipFirst = true)
            assertEquals(previous.skipping(4), query.context.limit)
            query.context.limit = previous
            query.bindLiteralLimit(SqlLimit.limit(5), skipFirst = false)
            assertEquals(previous.taking(5), query.context.limit)
        }
    }

    /** Failing the second operation leaves the first applied, exactly as two separate method calls do. */
    @Test
    fun preservesMutationOrderOnOverflow() {
        val prior = SqlLimit(offset = SqlExpr.NumberLiteral(Long.MAX_VALUE.toString()))
        val query = SubqueryUser().select()
        query.context.limit = prior
        val page = SqlLimit.limit(0, 1)
        assertFailsWith<IllegalArgumentException> { query.bindLiteralLimit(page, skipFirst = true) }
        assertSame(prior, query.context.limit)
        assertFailsWith<IllegalArgumentException> { query.bindLiteralLimit(page, skipFirst = false) }
        assertEquals(prior.taking(0), query.context.limit)
    }
}
