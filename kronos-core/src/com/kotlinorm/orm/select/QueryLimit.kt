/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit

/** Apply a tighter row bound while retaining an existing offset. */
internal fun SqlLimit?.taking(count: Int): SqlLimit {
    require(count >= 0) { "take count must be non-negative" }
    val previous = (this?.fetch?.limit as? SqlExpr.NumberLiteral)?.number?.toLongOrNull()
    val bound = minOf(count.toLong(), previous ?: count.toLong())
    return SqlLimit.limit(bound.toInt()).copy(offset = this?.offset)
}

/** Add an offset without losing an existing row bound. */
internal fun SqlLimit?.skipping(count: Int): SqlLimit {
    require(count >= 0) { "skip count must be non-negative" }
    val previous = (this?.offset as? SqlExpr.NumberLiteral)?.number?.toLongOrNull() ?: 0L
    require(previous <= Long.MAX_VALUE - count.toLong()) { "skip offset exceeds the supported range" }
    val next = previous + count.toLong()
    return (this ?: SqlLimit()).copy(offset = SqlExpr.NumberLiteral(next.toString()))
}
