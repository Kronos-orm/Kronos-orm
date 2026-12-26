/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.utils.IdentityHashMap

internal sealed interface FromSourceNode {
    data class Leaf(val source: FromSourceLeaf) : FromSourceNode

    data class Join(
        val left: FromSourceNode,
        val joinType: SqlJoinType,
        val right: FromSourceNode,
        val condition: JoinConditionSnapshot?
    ) : FromSourceNode
}

/** Flatten a nested operand into the new builder only once, without copying every prefix. */
internal fun FromSourceNode.appendLeavesTo(destination: MutableList<FromSourceLeaf>) {
    when (this) {
        is FromSourceNode.Leaf -> destination.add(source)
        is FromSourceNode.Join -> {
            left.appendLeavesTo(destination)
            right.appendLeavesTo(destination)
        }
    }
}

internal data class FromSourceLeaf(
    val pojo: KPojo,
    val query: KSelectable<*>? = null
)

internal data class JoinConditionSnapshot(
    val expression: SqlExpr,
    val parameters: Map<String, Any?>,
    val parameterFields: Map<String, Field>,
    val compiledSqlSlots: SqlSlotBindings?,
    val qualifiers: JoinSourceSnapshot<String>
)

internal fun FromSourceNode.rootLeaf(): FromSourceLeaf =
    when (this) {
        is FromSourceNode.Leaf -> source
        is FromSourceNode.Join -> left.rootLeaf()
    }

/**
 * Resolve values once in FROM order for an immutable set of source identities.
 * Most JOINs have very few sources. Scanning that short list avoids hashing and
 * allocating per-row buckets on every query. Wider trees use an identity index.
 * Equal data classes can denote different tables, and repeated use of the exact
 * same instance must return its last captured value in both representations.
 */
internal class JoinSourceSnapshot<V : Any>(
    private val sources: List<KPojo>,
    private val first: V?,
    private val second: V?,
    private val remaining: List<V>?
) {
    private val positions = if (sources.size > LINEAR_SCAN_LIMIT) indexSources() else null

    /**
     * When rewriting an ON expression, each occurrence must keep the exact name it
     * exported. A later occurrence of the same row cannot replace that earlier name.
     */
    inline fun forEachOccurrence(action: (KPojo, V) -> Unit) {
        if (first != null) action(sources[0], first)
        if (second != null) action(sources[1], second)
        val tail = remaining ?: return
        for (index in tail.indices) action(sources[index + 2], tail[index])
    }

    /** Resolve the last occurrence by identity and keep small joins allocation-free on lookup. */
    operator fun get(source: KPojo): V? {
        val tail = remaining
        if (tail != null) {
            val index = positions
            if (index != null) return index[source]?.let(tail::get) ?: directValue(source)
            for (offset in tail.indices.reversed()) {
                if (sources[offset + 2] === source) return tail[offset]
            }
        }
        return directValue(source)
    }

    private fun directValue(source: KPojo): V? = when {
        second != null && sources[1] === source -> second
        first != null && sources[0] === source -> first
        else -> null
    }

    /** Only the tail needs indexing. Repeated identities there take priority over the first pair. */
    private fun indexSources() = IdentityHashMap<KPojo, Int>().also { index ->
        for (position in 2 until sources.size) index[sources[position]] = position - 2
    }

    companion object {
        private const val LINEAR_SCAN_LIMIT = 8

        /**
         * Capture in FROM order, including repeated instances. Inline the two independent
         * readers so metadata resolution and qualifier lookup have separate call sites.
         * The snapshot constructor receives only values and cannot retain the callback.
         */
        inline fun <V : Any> capture(sources: List<KPojo>, read: (KPojo) -> V): JoinSourceSnapshot<V> {
            val first = sources.getOrNull(0)?.let(read)
            val second = sources.getOrNull(1)?.let(read)
            val tail = if (sources.size > 2) List(sources.size - 2) { read(sources[it + 2]) } else null
            return JoinSourceSnapshot(sources, first, second, tail)
        }
    }
}
