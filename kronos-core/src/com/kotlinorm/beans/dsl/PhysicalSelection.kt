/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.beans.dsl

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem

/**
 * The compiler already emits labeled columns and aggregate expressions. Record those
 * nodes in SQL order and keep only the field index needed by mapping and pagination.
 * The list handed to SqlQuery must never point back to a Field or to this callback.
 */
internal class PhysicalSelection {
    private val columns = Columns()
    private var closed = false
    private var mixedLabels: MutableSet<String>? = null
    val items: List<SqlSelectItem.Expr> get() = columns
    var fields: Map<String, Field> = emptyMap()
        private set

    /**
     * Two-column DTOs and grouped counts need no backing array. Wider DTOs grow a tail on demand.
     * Only this capture can append, so a published query exposes a read-only list.
     */
    private class Columns : AbstractList<SqlSelectItem.Expr>(), RandomAccess {
        private var firstItem: SqlSelectItem.Expr? = null
        private var secondItem: SqlSelectItem.Expr? = null
        private var tail: ArrayList<SqlSelectItem.Expr>? = null

        override val size: Int get() = if (firstItem == null) 0 else if (secondItem == null) 1 else 2 + (tail?.size ?: 0)

        override fun get(index: Int): SqlSelectItem.Expr = when (index) {
            0 -> firstItem
            1 -> secondItem
            else -> tail?.get(index - 2)
        } ?: throw IndexOutOfBoundsException("Projection column index $index, size $size")

        fun append(item: SqlSelectItem.Expr) {
            if (firstItem == null) firstItem = item
            else if (secondItem == null) secondItem = item
            else (tail ?: ArrayList<SqlSelectItem.Expr>(INITIAL_TAIL_CAPACITY).also { tail = it }).add(item)
        }
    }

    /**
     * A duplicate must reserve labels that come later, so defer the whole callback to
     * normal name allocation on the first collision. Bound the label scan for wide DTOs.
     * Only columns need a Field entry. COUNT and other computations carry SQL metadata.
     */
    fun append(item: SqlSelectItem.Expr, field: Field? = null): Boolean {
        if (closed) return false
        val label = item.metadata?.outputName ?: return false
        if (label.isBlank() || (field == null && item.alias != label)) return false
        if (!reserve(label)) return false
        if (field != null) indexField(label, field)
        columns.append(item)
        return true
    }

    /**
     * A two-column DTO needs neither a hash table nor an array of buckets.
     * Keep aliases captured separately from mutable fields, promoting to a
     * full ordered index only when a wider projection requires one.
     */
    private fun indexField(label: String, field: Field) {
        val index = fields
        when {
            index is LinkedHashMap -> index[label] = field
            index.isEmpty() -> fields = mapOf(label to field)
            index.size == 1 -> {
                val first = index.entries.first()
                fields = ProjectionFieldPair(first.key, first.value, label, field)
            }
            else -> fields = LinkedHashMap(index).also { it[label] = field }
        }
    }

    /** Keep normal equality and deduplication for nonstandard or overlapping fields. */
    fun selectedFields(): Set<Field> {
        val pair = fields as? ProjectionFieldPair ?: return fields.values.toSet()
        return pair.asFieldSet()
    }

    /**
     * Column-only DTOs already index every name. Small mixed projections such as a
     * group key plus COUNT need no extra set. Build a set once for wider mixed results.
     */
    private fun reserve(label: String): Boolean {
        if (fields.size == columns.size) return label !in fields
        if (columns.size < LABEL_INDEX_THRESHOLD) {
            for (index in columns.indices) if (columns[index].metadata?.outputName == label) return false
            return true
        }
        val labels = mixedLabels ?: columns.mapTo(HashSet()) { requireNotNull(it.metadata).outputName }
            .also { mixedLabels = it }
        return labels.add(label)
    }

    /** A caller can keep the DSL receiver after SELECT, but cannot append to a published list. */
    fun close() {
        mixedLabels = null
        closed = true
    }

    /** Reject descriptors renamed by a callback, or edited between capture and planning. */
    fun matchesFields(selected: Set<Field>? = null): Boolean {
        if (fields.isEmpty()) return true
        for (index in columns.indices) {
            val item = columns[index]
            val label = item.metadata?.outputName ?: return false
            val field = fields[label] ?: continue
            if (selected != null && field !in selected) return false
            if (field.name != label || (item.expr as? SqlExpr.Column)?.columnName != field.columnName) return false
        }
        return true
    }

    /**
     * Recreate the general representation only when a callback needs mutable views,
     * a derived source needs qualification, or the projection mixes in a subquery.
     * Use the original SQL label even if the live Field has since been renamed.
     */
    fun records(): MutableList<KTableForSelect.ProjectionItem> =
        columns.mapTo(ArrayList(columns.size)) { item ->
            val label = requireNotNull(item.metadata).outputName
            val field = fields[label]
            if (field == null) KTableForSelect.ProjectionItem.SelectItemValue(item)
            else KTableForSelect.ProjectionItem.FieldItem(field, item.expr as SqlExpr.Column, label)
        }
}

private const val INITIAL_TAIL_CAPACITY = 4
private const val LABEL_INDEX_THRESHOLD = 8
