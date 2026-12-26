/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlFetch
import com.kotlinorm.syntax.limit.SqlLimit

// First-result terminals all use the same immutable, offset-free bound.
private val firstRow = SqlLimit.limit(1)

/** Apply a tighter row bound while retaining an existing offset. */
internal fun SqlLimit?.taking(count: Int): SqlLimit {
    require(count >= 0) { "take count must be non-negative" }
    if (this == null) return if (count == 1) firstRow else pageLimit(count)
    if (fetch == null) {
        val literal = (offset as? SqlExpr.NumberLiteral)?.number
        val start = literal?.toIntOrNull()
        if (start != null && start >= 0 && start.toString() == literal) return pageLimit(count, start)
    }
    val previous = (fetch?.limit as? SqlExpr.NumberLiteral)?.number?.toLongOrNull()
    val bound = minOf(count.toLong(), previous ?: count.toLong())
    return SqlLimit(offset = offset, fetch = SqlFetch(SqlExpr.NumberLiteral(bound.toString())))
}

/** Add an offset without losing an existing row bound. */
internal fun SqlLimit?.skipping(count: Int): SqlLimit {
    require(count >= 0) { "skip count must be non-negative" }
    // skip(n).take(m) used to allocate the offset and its literal on every call,
    // even when the final pair was already cached. Preserve explicit OFFSET 0.
    if (this == null) return CompiledSqlAstCache.getOrBuild("pageOffset", count.toLong(), null, "") {
        SqlLimit(offset = SqlExpr.NumberLiteral(count.toString()))
    }
    val previous = (offset as? SqlExpr.NumberLiteral)?.number?.toLongOrNull() ?: 0L
    require(previous <= Long.MAX_VALUE - count.toLong()) { "skip offset exceeds the supported range" }
    val next = previous + count.toLong()
    return SqlLimit(offset = SqlExpr.NumberLiteral(next.toString()), fetch = fetch)
}

/**
 * A prebuilt page can be installed directly only on a query without bounds. Otherwise
 * replay its one or two literal operations through the ordinary DSL. Order matters when
 * an existing Long offset overflows: take(0).skip(1) must keep the earlier take even
 * though skip fails. The compiler supplies only non-negative Int literals here.
 */
internal inline fun SqlLimit.replayLiteral(
    skipFirst: Boolean,
    skip: (Int) -> Unit,
    take: (Int) -> Unit
) {
    if (skipFirst) offset?.let { skip(it.literalPageCount()) }
    fetch?.let { take(it.limit.literalPageCount()) }
    if (!skipFirst) offset?.let { skip(it.literalPageCount()) }
}

/** Only decode the compiler's node, never an existing query's expression or accumulated Long offset. */
private fun SqlExpr.literalPageCount(): Int = (this as SqlExpr.NumberLiteral).number.toInt()
