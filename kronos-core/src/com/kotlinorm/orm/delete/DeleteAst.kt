/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.delete

import com.kotlinorm.database.IndexedSnapshot
import com.kotlinorm.database.snapshotPredicate
import com.kotlinorm.orm.statement.mutationTable
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls

/**
 * Share an entire range delete or its logical UPDATE across invocations. DeletePlanner
 * still evaluates every strategy and registers fresh bindings before calling this cache.
 * Only the planner's named strategy assignments and active-row check can be supplied here.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object DeleteAst {
    private const val SIZE = 256
    private val plans = atomicArrayOfNulls<Plan>(SIZE)

    private class Plan(
        val table: String,
        val predicate: SqlExpr,
        val assignments: List<SqlUpdateSetPair>?,
        val active: SqlExpr?,
        val statement: SqlDmlStatement
    )

    /**
     * Null assignments mean a physical delete. Compare the complete predicate, including
     * slot IDs, before sharing it. Snapshot only on misses so a hit creates no SQL nodes.
     * Unsupported expressions retain their original identity and never enter the cache.
     */
    fun statement(
        table: String,
        predicate: SqlExpr?,
        assignments: List<SqlUpdateSetPair>? = null,
        active: SqlExpr? = null
    ): SqlDmlStatement {
        if (predicate == null) return build(table, null, assignments, active)
        val index = (table.hashCode() * 2 + if (assignments == null) 0 else 1) and (SIZE - 1)
        val previous = plans.loadAt(index)
        if (previous != null && previous.table == table && previous.predicate == predicate &&
            previous.active == active && previous.assignments == assignments
        ) return previous.statement

        // Do not retain mutable identifier parts, IN lists or lists owned by the planner.
        val snapshot = predicate.snapshotPredicate()?.takeIf { it == predicate }
            ?: return build(table, predicate, assignments, active)
        val pairs = assignments?.let { IndexedSnapshot(it.toList()) }
        val statement = build(table, snapshot, pairs, active)
        plans.compareAndSetAt(index, previous, Plan(table, snapshot, pairs, active, statement))
        return statement
    }

    /** Combine the caller's entire filter with the active-row check, preserving OR grouping. */
    private fun build(
        table: String,
        predicate: SqlExpr?,
        assignments: List<SqlUpdateSetPair>?,
        active: SqlExpr?
    ): SqlDmlStatement {
        val target = mutationTable(table)
        if (assignments == null) return SqlDmlStatement.Delete(table = target, where = predicate)
        val where = when {
            active == null -> predicate
            predicate == null -> active
            else -> SqlExpr.Binary(predicate, SqlBinaryOperator.And, active)
        }
        return SqlDmlStatement.Update(table = target, setPairs = assignments, where = where)
    }
}
