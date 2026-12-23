/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import kotlin.concurrent.Volatile

/**
 * Consecutive relation loads often have the same foreign key and batch width.
 * Reuse only immutable placeholders. The caller owns its list and all bound values.
 * A different batch shape replaces the slot without invalidating in-flight queries.
 */
internal object MembershipParameters {
    private const val MAX_WIDTH = 256
    private const val MAX_NAME_LENGTH = 256

    @Volatile
    private var recent: Layout? = null

    /** Keep the shared array private so editing the exposed SQL tree cannot change later queries. */
    private class Layout(val name: String, val width: Int) {
        private val items = Array(width) { index ->
            SqlExpr.Parameter(SqlParameter.Named(if (index == 0) name else "$name@$index"))
        }

        operator fun get(index: Int): SqlExpr.Parameter = items[index]
    }

    /**
     * Bind a fresh namespace in encounter order, retaining neither keys nor entities.
     * Large batches and unusual names stay on the general binding path. Only callers
     * with an unused namespace may reuse this layout without resolving collisions.
     */
    fun bind(
        name: String,
        values: Collection<Any>,
        parameters: MutableMap<String, Any?>
    ): List<SqlExpr.Parameter>? {
        val width = values.size
        if (width !in 2..MAX_WIDTH || name.length > MAX_NAME_LENGTH) return null
        // Use one local snapshot even when a competing request publishes another layout.
        val layout = recent?.takeIf { it.name == name && it.width == width }
            ?: Layout(name, width).also { recent = it }
        return values.mapIndexed { index, value ->
            val item = layout[index]
            parameters[(item.parameter as SqlParameter.Named).name] = value
            item
        }
    }
}
