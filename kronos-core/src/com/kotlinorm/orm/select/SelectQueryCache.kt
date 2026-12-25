/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.database.physicalSnapshot
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.utils.RuntimeReentrantLock
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls

/**
 * Share only the immutable physical SELECT accepted by the renderer's snapshot rules.
 * Planning already resolved every alias and bound every value before this lookup. A hit
 * needs neither a candidate Select nor a new FROM list. A different WHERE, JOIN, range
 * bound, grouping or ordering must match independently of the inexpensive bucket hash.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object SelectQueryCache {
    // index() uses a mask, so the number of buckets must be a power of two.
    private const val BUCKET_COUNT = 256
    private const val LOCK_STRIPE_COUNT = 16
    private const val MAX_CACHED_SELECT_ITEMS = 32
    private const val MAX_CACHED_ORDER_ITEMS = 8
    private const val HASH_MULTIPLIER = 31

    private val queries = atomicArrayOfNulls<SqlQuery.Select>(BUCKET_COUNT)
    private val locks = Array(LOCK_STRIPE_COUNT) { RuntimeReentrantLock() }

    /** Identity is sufficient here because publication requires a detached physical snapshot. */
    fun owns(query: SqlQuery.Select): Boolean {
        val source = query.from.singleOrNull() ?: return false
        val index = index(source, query.select, query.orderBy, query.groupBy, query.limit, query.where)
        return queries.loadAt(index) === query
    }

    /**
     * Physical projections, including constructor DTOs, are rebuilt by fresh callbacks on
     * every use. Preserve the independent mutable list exposed by default entity queries.
     * Unknown sources and complex clauses keep the ordinary planner's exact node objects.
     */
    fun assemble(
        explicit: Boolean,
        quantifier: SqlQuantifier?,
        select: List<SqlSelectItem>,
        from: SqlTable,
        where: SqlExpr?,
        groupBy: SqlGroup?,
        having: SqlExpr?,
        orderBy: List<SqlOrderingItem>,
        limit: SqlLimit?,
        lock: SqlLock?
    ): SqlQuery.Select {
        fun build() = SqlQuery.Select(
            quantifier, select, listOf(from), where, groupBy, having,
            orderBy = orderBy, limit = limit, lock = lock
        )
        if (!explicit || lock != null || having != null) return build()
        if (select.size !in 1..MAX_CACHED_SELECT_ITEMS || orderBy.size > MAX_CACHED_ORDER_ITEMS) return build()
        if (from !is SqlTable.Ident && from !is SqlTable.Join) return build()
        if (where != null && where !is SqlExpr.Binary && where !is SqlExpr.In && where !is SqlExpr.Between) return build()

        // A hash collision merely replaces a bucket. Check all resolved inputs, not just
        // the query's call site, since dynamic predicates and aliases change the shape.
        val index = index(from, select, orderBy, groupBy, limit, where)
        fun hit(): SqlQuery.Select? {
            val query = queries.loadAt(index) ?: return null
            return query.takeIf {
                it.quantifier == quantifier && it.limit == limit && it.groupBy == groupBy &&
                    it.from[0] == from && it.where == where && it.orderBy == orderBy && it.select == select
            }
        }
        hit()?.let { return it }
        return locks[index % locks.size].withLock {
            hit()?.let { return@withLock it }
            val query = build()
            val frozen = query.physicalSnapshot() ?: return@withLock query
            queries.storeAt(index, frozen)
            frozen
        }
    }

    /** Never hash the whole tree or a captured argument just to locate a potential entry. */
    private fun index(
        source: SqlTable,
        select: List<SqlSelectItem>,
        orderBy: List<SqlOrderingItem>,
        groupBy: SqlGroup?,
        limit: SqlLimit?,
        where: SqlExpr?
    ): Int {
        val table = (source as? SqlTable.Ident) ?: ((source as? SqlTable.Join)?.left as? SqlTable.Ident)
        var hash = table?.name.hashCode()
        hash = hash * HASH_MULTIPLIER + select.size
        hash = hash * HASH_MULTIPLIER + (select.firstOrNull() as? SqlSelectItem.Expr)?.alias.hashCode()
        hash = hash * HASH_MULTIPLIER + orderBy.size
        hash = hash * HASH_MULTIPLIER + (groupBy?.items?.size ?: 0)
        hash = hash * HASH_MULTIPLIER + ((limit?.fetch?.limit as? SqlExpr.NumberLiteral)?.number?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + ((limit?.offset as? SqlExpr.NumberLiteral)?.number?.hashCode() ?: 0)
        // First page, subsequent pages and exact lookups often differ only by predicate.
        // Distribute them across stripes without inspecting a single bound value.
        hash = hash * HASH_MULTIPLIER + (orderBy.firstOrNull()?.ordering?.ordinal ?: -1)
        hash = hash * HASH_MULTIPLIER + predicateBucket(where).ordinal
        return hash and (queries.size - 1)
    }

    /** Ordinals only partition this in-memory cache and are never stored in SQL or metadata. */
    private enum class PredicateBucket {
        Absent, Membership, Between, Equal, GreaterThan, LessThan, And, Or, OtherBinary, Other
    }

    /**
     * The bucket is a cheap discriminator, never a substitute for structural equality.
     * Keep custom operators and literals opaque, since hashing them can inspect user SQL.
     */
    private fun predicateBucket(where: SqlExpr?): PredicateBucket = when (where) {
        null -> PredicateBucket.Absent
        is SqlExpr.In -> PredicateBucket.Membership
        is SqlExpr.Between -> PredicateBucket.Between
        is SqlExpr.Binary -> when (where.operator) {
            SqlBinaryOperator.Equal -> PredicateBucket.Equal
            SqlBinaryOperator.GreaterThan -> PredicateBucket.GreaterThan
            SqlBinaryOperator.LessThan -> PredicateBucket.LessThan
            SqlBinaryOperator.And -> PredicateBucket.And
            SqlBinaryOperator.Or -> PredicateBucket.Or
            else -> PredicateBucket.OtherBinary
        }
        else -> PredicateBucket.Other
    }
}
