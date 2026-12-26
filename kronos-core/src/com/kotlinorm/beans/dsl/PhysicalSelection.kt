/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.beans.dsl

import com.kotlinorm.database.isFrozenLabel
import com.kotlinorm.orm.select.projectedColumn
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope

/**
 * The compiler already emits labeled columns and aggregate expressions. Record those
 * nodes in SQL order and keep only the field index needed by mapping and pagination.
 * The list handed to SqlQuery must never point back to a Field or to this callback.
 */
@PublishedApi
internal class PhysicalSelection {
    private val columns = Columns()
    private var closed = false
    private var mixedLabels: MutableSet<String>? = null
    val items: List<SqlSelectItem.Expr> get() = columns
    private var firstField: Field? = null
    private var firstLabel: String? = null
    // A lone physical column already has both pieces of its result index.
    // Keep its original label even if the caller edits the descriptor later.
    val singleField: Field? get() = if (columns.size == 1) firstField else null
    val singleLabel: String get() = checkNotNull(firstLabel)

    private var fieldIndex: Map<String, Field> = emptyMap()
    val fields: Map<String, Field>
        get() {
            // A pair can populate its index directly. Materialize a singleton
            // only if this capture ends here or the callback asks for a view.
            val first = firstField ?: return fieldIndex
            if (fieldIndex.isEmpty()) fieldIndex = mapOf(checkNotNull(firstLabel) to first)
            return fieldIndex
        }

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
     * Validate each occurrence separately. A DTO may read the same property under two
     * different labels, and a later descriptor can change the current naming policy.
     * Only the mismatched item needs a fresh lookup. A duplicate label still returns
     * false so the caller can allocate names across the whole projection.
     */
    fun appendColumn(field: Field, candidate: SqlSelectItem.Expr? = null): Boolean {
        if (!field.isColumn || field.name.isBlank()) return false
        // Read the descriptor in callback order even if a custom getter is stateful.
        val name = field.columnName
        val alias = field.name.takeUnless { it == field.columnName }
        val item = if (candidate != null && candidate.matchesColumn(name, alias)) candidate
            else projectedColumn(name, alias)
        // The first physical column cannot collide. Its metadata is already
        // verified or was built from the live names above. Mixed projections
        // and additional columns still reserve their labels in encounter order.
        if (!closed && columns.size == 0) {
            val label = item.metadata?.outputName ?: return false
            if (label.isBlank()) return false
            firstField = field
            firstLabel = label
            columns.append(item)
            return true
        }
        return append(item, field)
    }

    /**
     * The running application can override the compiler's naming convention. Require a
     * matching unqualified source, output label and reference scope before using its node.
     * All three references must point at the same immutable physical column.
     */
    private fun SqlSelectItem.Expr.matchesColumn(name: String, label: String?): Boolean {
        if (alias != label) return false
        val column = expr as? SqlExpr.Column ?: return false
        if (column.tableName != null || column.qualifier != null || column.columnName != name ||
            !column.identifier.isFrozenLabel(name)
        ) return false
        val metadata = metadata ?: return false
        val source = metadata.source ?: return false
        val scope = if (label == null) SqlSelectItemSourceScope.Source else SqlSelectItemSourceScope.Selected
        return metadata.expression === column && metadata.outputName == (label ?: name) &&
            metadata.userReferenceable && metadata.scope == scope && source.tableName == null &&
            source.qualifier == null && source.columnName == name && source.identifier.isFrozenLabel(name)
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
        val first = firstField
        val index = fieldIndex
        when {
            first != null -> {
                fieldIndex = ProjectionFieldPair(checkNotNull(firstLabel), first, label, field)
                firstField = null
                firstLabel = null
            }
            index is LinkedHashMap -> index[label] = field
            // Copy the two stored slots directly. Iterating the pair would first
            // materialize its read-only entries map just to copy it again.
            index is ProjectionFieldPair -> fieldIndex = LinkedHashMap<String, Field>().apply {
                put(index.firstLabel, index.firstField)
                put(index.secondLabel, index.secondField)
                put(label, field)
            }
            index.isEmpty() -> {
                firstField = field
                firstLabel = label
            }
            else -> fieldIndex = LinkedHashMap(index).also { it[label] = field }
        }
    }

    /** Keep normal equality and deduplication for nonstandard or overlapping fields. */
    fun selectedFields(): Set<Field> {
        firstField?.let { return setOf(it) }
        val pair = fields as? ProjectionFieldPair ?: return fields.values.toSet()
        return pair.asFieldSet()
    }

    /**
     * Column-only DTOs already index every name. Small mixed projections such as a
     * group key plus COUNT need no extra set. Build a set once for wider mixed results.
     */
    private fun reserve(label: String): Boolean {
        if (firstField != null && columns.size == 1) return label != firstLabel
        if (fieldIndex.size == columns.size) return label !in fieldIndex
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
        // A compiler holder can publish a closed, field-free selection to many threads.
        if (closed) return
        mixedLabels = null
        closed = true
    }

    /** Reject descriptors renamed by a callback, or edited between capture and planning. */
    fun matchesFields(selected: Set<Field>? = null): Boolean {
        // Validate a scalar without constructing a singleton map just to look up its own key.
        val scalar = singleField
        if (scalar != null) {
            return (selected == null || scalar in selected) && scalar.name == firstLabel &&
                (columns[0].expr as? SqlExpr.Column)?.columnName == scalar.columnName
        }
        val indexByLabel = fields
        if (indexByLabel.isEmpty()) return true
        // Exactly two indexed fields and two items imply positional correspondence.
        // Wider or computed selections may interleave expressions without fields.
        if (indexByLabel is ProjectionFieldPair && columns.size == 2 && selected == null) {
            return indexByLabel.firstField.matchesColumn(0, indexByLabel.firstLabel) &&
                indexByLabel.secondField.matchesColumn(1, indexByLabel.secondLabel)
        }
        for (index in columns.indices) {
            val item = columns[index]
            val label = item.metadata?.outputName ?: return false
            val field = indexByLabel[label] ?: continue
            if (selected != null && field !in selected) return false
            if (field.name != label || (item.expr as? SqlExpr.Column)?.columnName != field.columnName) return false
        }
        return true
    }

    /** Compare the mutable declaration against its original output slot after all getters ran. */
    private fun Field.matchesColumn(index: Int, label: String): Boolean =
        name == label && (columns[index].expr as? SqlExpr.Column)?.columnName == columnName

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
