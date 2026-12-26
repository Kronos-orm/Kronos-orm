/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.database.physicalSnapshot
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.utils.RuntimeReentrantLock
import kotlin.concurrent.Volatile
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

    // Remember a bucket, never a second query reference. An eviction or racing
    // publication can change the hint but cannot restore an evicted statement.
    @Volatile private var recentBucket = 0

    /** Identity is sufficient here because publication requires a detached physical snapshot. */
    fun owns(query: SqlQuery.Select): Boolean {
        if (queries.loadAt(recentBucket) === query) return true
        val source = query.from.singleOrNull() ?: return false
        val index = index(source, query.select, query.orderBy, query.groupBy, query.limit, query.where)
        return queries.loadAt(index) === query
    }

    /**
     * A single-table SELECT often has neither a group nor an order, or just one of each.
     * Check those expressions directly against the same snapshots used by [assemble].
     * No FROM, GROUP BY or ORDER BY wrapper is needed for a hit. A miss cannot publish
     * anything here, so the usual snapshot rules remain the only admission policy.
     */
    fun findPhysical(
        tableName: String,
        select: List<SqlSelectItem>,
        where: SqlExpr?,
        group: SqlExpr?,
        order: SqlExpr?,
        direction: SqlOrdering?,
        quantifier: SqlQuantifier?,
        limit: SqlLimit?
    ): SqlQuery.Select? {
        // Repeated compiler nodes can be compared directly with their frozen counterparts.
        // Never call equality on a caller's expression while probing an unrelated bucket.
        val recent = queries.loadAt(recentBucket)
        if (recent != null && recent.matchesIdentity(where, limit, quantifier, tableName) &&
            recent.matchesKeys(group, order, direction, byIdentity = true) && recent.sameProjection(select)
        ) return recent

        // A rebuilt but structurally equal expression can still hit its regular bucket.
        val index = index(tableName, select, keyCount(order), direction, keyCount(group), limit, where)
        val query = queries.loadAt(index) ?: return null
        if (!query.matchesShape(quantifier, limit, tableName, group, order, direction)) return null
        return query.takeIf { it.where == where && it.select == select }
    }

    private fun keyCount(key: SqlExpr?): Int = if (key == null) 0 else 1

    private fun SqlQuery.Select.matchesIdentity(
        predicate: SqlExpr?,
        page: SqlLimit?,
        mode: SqlQuantifier?,
        table: String
    ): Boolean = where === predicate && limit === page && quantifier === mode && matchesTable(table)

    private fun SqlQuery.Select.matchesShape(
        mode: SqlQuantifier?,
        page: SqlLimit?,
        table: String,
        group: SqlExpr?,
        order: SqlExpr?,
        direction: SqlOrdering?
    ): Boolean = quantifier == mode && limit == page && matchesTable(table) &&
        matchesKeys(group, order, direction, byIdentity = false)

    private fun SqlQuery.Select.matchesKeys(
        group: SqlExpr?,
        order: SqlExpr?,
        direction: SqlOrdering?,
        byIdentity: Boolean
    ): Boolean = matchesGroup(group, byIdentity) && matchesOrder(order, direction, byIdentity)

    /** Match every position. The outer list belongs to this execution and cannot be retained. */
    private fun SqlQuery.Select.sameProjection(items: List<SqlSelectItem>): Boolean {
        if (select.size != items.size) return false
        for (index in items.indices) if (select[index] !== items[index]) return false
        return true
    }

    /** A literal dot in one identifier cannot match a database-qualified table. */
    private fun SqlQuery.Select.matchesTable(name: String): Boolean {
        val table = from[0] as? SqlTable.Ident ?: return false
        return table.name == name && table.alias == null &&
            table.identifier.parts.size == 1 && table.identifier.last == name
    }

    /** Grouping sets and quantified groups do not represent one unmodified expression. */
    private fun SqlQuery.Select.matchesGroup(key: SqlExpr?, byIdentity: Boolean): Boolean {
        if (key == null) return groupBy == null
        val group = groupBy ?: return false
        val item = (group.items.singleOrNull() as? SqlGroupingItem.Expr)?.item ?: return false
        return group.quantifier == null && (item === key || !byIdentity && item == key)
    }

    /** Preserve explicit NULL ordering even if the direction and expression compare equal. */
    private fun SqlQuery.Select.matchesOrder(key: SqlExpr?, direction: SqlOrdering?, byIdentity: Boolean): Boolean {
        if (key == null) return direction == null && orderBy.isEmpty()
        val item = orderBy.singleOrNull() ?: return false
        return item.ordering == direction && item.nullsOrdering == null &&
            (item.expr === key || !byIdentity && item.expr == key)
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
        if (!cacheableProjection(explicit, lock, having, select, orderBy)) return build()
        if (!cacheableSource(from, where)) return build()

        // A hash collision merely replaces a bucket. Check all resolved inputs, not just
        // the query's call site, since dynamic predicates and aliases change the shape.
        val index = index(from, select, orderBy, groupBy, limit, where)
        fun hit(): SqlQuery.Select? {
            val query = queries.loadAt(index) ?: return null
            return query.takeIf { it.matchesStatement(quantifier, limit, groupBy, from, where, orderBy, select) }
        }
        hit()?.let { return it }
        return locks[index % locks.size].withLock {
            hit()?.let { return@withLock it }
            val query = build()
            val frozen = query.physicalSnapshot() ?: return@withLock query
            queries.storeAt(index, frozen)
            // Publish only after snapshot validation. Hits never contend on this write.
            if (from is SqlTable.Ident && from.alias == null) recentBucket = index
            frozen
        }
    }

    private fun cacheableProjection(
        explicit: Boolean,
        lock: SqlLock?,
        having: SqlExpr?,
        select: List<SqlSelectItem>,
        orderBy: List<SqlOrderingItem>
    ): Boolean = explicit && lock == null && having == null &&
        select.size in 1..MAX_CACHED_SELECT_ITEMS && orderBy.size <= MAX_CACHED_ORDER_ITEMS

    private fun cacheableSource(from: SqlTable, where: SqlExpr?): Boolean =
        (from is SqlTable.Ident || from is SqlTable.Join) &&
            (where == null || where is SqlExpr.Binary || where is SqlExpr.In || where is SqlExpr.Between)

    private fun SqlQuery.Select.matchesStatement(
        mode: SqlQuantifier?,
        page: SqlLimit?,
        grouping: SqlGroup?,
        source: SqlTable,
        predicate: SqlExpr?,
        ordering: List<SqlOrderingItem>,
        projection: List<SqlSelectItem>
    ): Boolean = quantifier == mode && limit == page && groupBy == grouping &&
        from[0] == source && where == predicate && orderBy == ordering && select == projection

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
        return index(
            table?.name, select, orderBy.size, orderBy.firstOrNull()?.ordering,
            groupBy?.items?.size ?: 0, limit, where
        )
    }

    /** Use the same bucket before and after SQL nodes are assembled, including on JOIN collisions. */
    private fun index(
        tableName: String?,
        select: List<SqlSelectItem>,
        orderCount: Int,
        direction: SqlOrdering?,
        groupCount: Int,
        limit: SqlLimit?,
        where: SqlExpr?
    ): Int {
        var hash = tableName.hashCode()
        hash = hash * HASH_MULTIPLIER + select.size
        // Scalar selections usually have no alias. Keep two different single columns
        // and two compiled lookups over the same column from constantly evicting each other.
        // A pair of range comparisons has its first slot one level below AND/OR.
        // Look at most one level deeper, keeping both probes independent of tree depth.
        val binary = where as? SqlExpr.Binary
        val operand = binary?.right as? SqlExpr.Parameter
            ?: (binary?.left as? SqlExpr.Binary)?.right as? SqlExpr.Parameter
        hash = hash * HASH_MULTIPLIER + (operand?.parameter as? SqlParameter.SlotRef).hashCode()
        val first = select.firstOrNull() as? SqlSelectItem.Expr
        hash = hash * HASH_MULTIPLIER + (first?.alias ?: (first?.expr as? SqlExpr.Column)?.columnName).hashCode()
        hash = hash * HASH_MULTIPLIER + orderCount
        hash = hash * HASH_MULTIPLIER + groupCount
        hash = hash * HASH_MULTIPLIER + ((limit?.fetch?.limit as? SqlExpr.NumberLiteral)?.number?.hashCode() ?: 0)
        hash = hash * HASH_MULTIPLIER + ((limit?.offset as? SqlExpr.NumberLiteral)?.number?.hashCode() ?: 0)
        // First page, subsequent pages and exact lookups often differ only by predicate.
        // Distribute them across stripes without inspecting a single bound value.
        hash = hash * HASH_MULTIPLIER + (direction?.ordinal ?: -1)
        hash = hash * HASH_MULTIPLIER + predicateBucket(where).ordinal
        return hash and (queries.size - 1)
    }

    /** Ordinals only partition this in-memory cache and are never stored in SQL or metadata. */
    private enum class PredicateBucket {
        Absent, Membership, Between, Equal, GreaterThan, LessThan, And, Or, OtherBinary, Other, IsNull, IsNotNull, NotMembership
    }

    /**
     * The bucket is a cheap discriminator, never a substitute for structural equality.
     * Keep custom operators and literals opaque, since hashing them can inspect user SQL.
     */
    private fun predicateBucket(where: SqlExpr?): PredicateBucket = when (where) {
        null -> PredicateBucket.Absent
        is SqlExpr.In -> if (where.withNot) PredicateBucket.NotMembership else PredicateBucket.Membership
        is SqlExpr.Between -> PredicateBucket.Between
        is SqlExpr.Binary -> binaryBucket(where)
        else -> PredicateBucket.Other
    }

    private fun binaryBucket(where: SqlExpr.Binary): PredicateBucket = when (val op = where.operator) {
        SqlBinaryOperator.Equal -> PredicateBucket.Equal
        SqlBinaryOperator.GreaterThan -> PredicateBucket.GreaterThan
        SqlBinaryOperator.LessThan -> PredicateBucket.LessThan
        SqlBinaryOperator.And -> PredicateBucket.And
        SqlBinaryOperator.Or -> PredicateBucket.Or
        is SqlBinaryOperator.Is -> isBucket(where.right, op.withNot)
        else -> PredicateBucket.OtherBinary
    }

    private fun isBucket(right: SqlExpr, negated: Boolean): PredicateBucket = when {
        right !== SqlExpr.NullLiteral -> PredicateBucket.OtherBinary
        negated -> PredicateBucket.IsNotNull
        else -> PredicateBucket.IsNull
    }
}
