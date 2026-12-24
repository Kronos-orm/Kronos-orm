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
    private val queries = atomicArrayOfNulls<SqlQuery.Select>(256)
    private val locks = Array(16) { RuntimeReentrantLock() }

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
        if (!explicit || lock != null || having != null || select.size !in 1..32 || orderBy.size > 8) return build()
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
        hash = hash * 31 + select.size
        hash = hash * 31 + (select.firstOrNull() as? SqlSelectItem.Expr)?.alias.hashCode()
        hash = hash * 31 + orderBy.size
        hash = hash * 31 + (groupBy?.items?.size ?: 0)
        hash = hash * 31 + ((limit?.fetch?.limit as? SqlExpr.NumberLiteral)?.number?.hashCode() ?: 0)
        hash = hash * 31 + ((limit?.offset as? SqlExpr.NumberLiteral)?.number?.hashCode() ?: 0)
        // First page, subsequent pages and exact lookups often differ only by predicate.
        // Distribute them across stripes without inspecting a single bound value.
        hash = hash * 31 + (orderBy.firstOrNull()?.ordering?.ordinal ?: -1)
        hash = hash * 31 + predicateBucket(where)
        return hash and (queries.size - 1)
    }

    /**
     * The bucket is a cheap discriminator, never a substitute for structural equality.
     * Keep custom operators and literals opaque: even hashing them can inspect user SQL.
     */
    private fun predicateBucket(where: SqlExpr?): Int = when (where) {
        null -> 0
        is SqlExpr.In -> 1
        is SqlExpr.Between -> 2
        is SqlExpr.Binary -> when (where.operator) {
            SqlBinaryOperator.Equal -> 3
            SqlBinaryOperator.GreaterThan -> 4
            SqlBinaryOperator.LessThan -> 5
            SqlBinaryOperator.And -> 6
            SqlBinaryOperator.Or -> 7
            else -> 8
        }
        else -> 9
    }
}
