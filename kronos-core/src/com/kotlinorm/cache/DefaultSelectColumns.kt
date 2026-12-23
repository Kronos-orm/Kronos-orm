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
internal class DefaultSelectColumns(
    private val columns: List<Field>,
    private val resultFields: List<Field> = columns
) : AbstractList<Field>() {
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
     * SQL contains only physical columns, but the result metadata also lists relations
     * in declaration order. Require the entire target to match by identity before
     * skipping the regular merge. An ignored field or replacement cache entry must
     * still go through KSelectable, even when the visible SQL names are identical.
     */
    fun resultColumns(target: Set<Field>): CheckedResultColumns? {
        if (target.size != resultFields.size) return null
        var index = 0
        for (field in target) {
            if (field !== resultFields[index++] || field.kType == null || field.name.isBlank()) return null
        }
        val previous = results
        if (previous != null && previous.matches(resultFields)) return previous

        // A relation renamed to a physical label can change which descriptor wins
        // on the second pass. Only cache the unambiguous merge for such entities.
        val checked = CheckedResultColumns(resultFields)
        if (resultFields !== columns && checked.size != resultFields.size) return null
        results = checked
        return checked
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
