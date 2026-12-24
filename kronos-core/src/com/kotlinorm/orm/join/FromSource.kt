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
    val leaves: List<FromSourceLeaf>

    data class Leaf(
        val source: FromSourceLeaf
    ) : FromSourceNode {
        override val leaves: List<FromSourceLeaf> = listOf(source)
    }

    data class Join(
        val left: FromSourceNode,
        val joinType: SqlJoinType,
        val right: FromSourceNode,
        val condition: JoinConditionSnapshot?
    ) : FromSourceNode {
        override val leaves: List<FromSourceLeaf> = left.leaves + right.leaves
    }
}

internal data class FromSourceLeaf(
    val pojo: KPojo,
    val query: KSelectable<*>? = null
)

internal data class SourceQualifierSnapshot(
    val source: KPojo,
    val qualifier: String
)

internal data class JoinConditionSnapshot(
    val expression: SqlExpr,
    val parameters: Map<String, Any?>,
    val parameterFields: Map<String, Field>,
    val compiledSqlSlots: SqlSlotBindings,
    val qualifiers: List<SourceQualifierSnapshot>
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
internal class JoinSourceSnapshot<V : Any>(private val sources: List<KPojo>, capture: (KPojo) -> V) {
    private val values = sources.map(capture)
    private val positions = if (sources.size <= LINEAR_SCAN_LIMIT) null else {
        IdentityHashMap<KPojo, Int>().also { index ->
            for (position in sources.indices) index[sources[position]] = position
        }
    }

    /** Resolve by reference identity without calling the entity's equals or hashCode. */
    operator fun get(source: KPojo): V? {
        val index = positions
        if (index != null) return index[source]?.let(values::get)
        for (position in sources.indices.reversed()) {
            if (sources[position] === source) return values[position]
        }
        return null
    }

    private companion object {
        const val LINEAR_SCAN_LIMIT = 8
    }
}
