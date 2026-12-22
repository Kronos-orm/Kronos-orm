/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.cache

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.CheckedResultColumns
import com.kotlinorm.syntax.statement.SqlSelectItem
import kotlin.concurrent.Volatile

/**
 * The existing metadata LRU owns these columns and their two independent snapshots.
 * Neither snapshot retains a query, parameter value, receiver, wrapper or callback.
 * Only ordinary fields have stable accessors. Custom subclasses keep their original
 * lookup frequency and never enter this path.
 */
internal class DefaultSelectColumns(private val columns: List<Field>) : AbstractList<Field>() {
    override val size: Int get() = columns.size
    override fun get(index: Int): Field = columns[index]

    @Volatile private var projection: Projection? = null
    @Volatile private var results: CheckedResultColumns? = null

    /**
     * Reuse only unqualified physical columns. Each caller owns the outer list so
     * appending pagination fields or editing a previously returned query is isolated.
     * Capture the spelling separately because Field equality ignores some mutations.
     */
    fun selectItems(create: (String, String) -> SqlSelectItem.Expr): List<SqlSelectItem> {
        val previous = projection
        if (previous != null && previous.matches(columns)) return ArrayList(previous.items)

        // Publish the private snapshot only after every identifier has been validated.
        val names = Array(size) { columns[it].name }
        val physical = Array(size) { columns[it].columnName }
        // Pass the captured spellings to the builder. Never read mutable fields a
        // second time and accidentally publish an expression under another key.
        val items = List(size) { create(names[it], physical[it]) }
        projection = Projection(names, physical, items)
        return ArrayList(items)
    }

    /**
     * Only an exact, ordered identity match can skip the regular merge of target and
     * source fields. An ignored column, untyped property, new cache entry or reordered
     * projection must still go through the full merge in KSelectable.
     */
    fun resultColumns(target: Set<Field>): CheckedResultColumns? {
        if (target.size != size) return null
        var index = 0
        for (field in target) {
            if (field !== columns[index++] || field.kType == null || field.name.isBlank()) return null
        }
        val previous = results
        if (previous != null && previous.matches(columns)) return previous
        // A concurrent miss may build another equal snapshot. Only immutable maps are published.
        return CheckedResultColumns(columns).also { results = it }
    }

    private class Projection(
        val names: Array<String>,
        val physical: Array<String>,
        val items: List<SqlSelectItem.Expr>
    ) {
        /** Read live labels so renaming a cached Field invalidates both alias and expression. */
        fun matches(fields: List<Field>): Boolean = fields.indices.all { index ->
            fields[index].name == names[index] && fields[index].columnName == physical[index]
        }
    }
}
