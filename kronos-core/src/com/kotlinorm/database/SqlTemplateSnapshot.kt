/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias

private const val MAX_MEMBERSHIP_PARAMETERS = 256
private const val MAX_PREDICATE_DEPTH = 6
private const val MAX_NAME_LENGTH = 256
private const val SINGLE_ELEMENT_LIST_HASH_SEED = 31

/**
 * Ordinary list equality allocates iterators for both sides of every identifier, including
 * single-part column and table names. Compare by position on the private snapshot instead.
 * The surrounding data classes still check every property, including future additions.
 * Only pass newly created, privately owned lists. No caller list is retained.
 */
internal class IndexedSnapshot<T>(private val items: List<T>) : AbstractList<T>(), RandomAccess {
    override val size: Int get() = items.size
    override fun get(index: Int): T = items[index]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*> || size != other.size) return false
        for (index in 0 until size) {
            if (items[index] != other[index]) return false
        }
        return true
    }

    override fun hashCode(): Int = items.hashCode()
}

/**
 * A Kotlin List may be a live view of a mutable backing array. Only this private
 * representation stores the immutable label itself, so recognizing it never trusts
 * a caller's list, even when that list currently has just one element.
 */
private class FrozenIdentifierPart(val label: String) : AbstractList<String>(), RandomAccess {
    override val size: Int get() = 1

    // The caller may own a different list implementation. Compare by index without
    // obtaining a mutable iterator or using a hash as a proxy for equality.
    override fun equals(other: Any?): Boolean =
        this === other || (other is List<*> && other.size == 1 && label == other[0])

    override fun hashCode(): Int = SINGLE_ELEMENT_LIST_HASH_SEED + label.hashCode()

    override fun get(index: Int): String {
        if (index != 0) throw IndexOutOfBoundsException("Identifier part $index")
        return label
    }
}

/** IR emits this immutable identifier for the reusable parts of a physical SQL column. */
@PublishedApi
internal fun String.snapshotIdentifier(): SqlIdentifier = SqlIdentifier(FrozenIdentifierPart(this))

/** Reuse only a label whose parts cannot be edited after the template has been published. */
internal fun SqlIdentifier.isFrozenLabel(name: String): Boolean = (parts as? FrozenIdentifierPart)?.label == name

/** Create cache-owned column names once when a compiled predicate is first encountered. */
internal fun snapshotColumn(table: String?, column: String): SqlExpr.Column =
    SqlExpr.Column(table, column, table?.snapshotIdentifier(), column.snapshotIdentifier())

private fun SqlIdentifier.snapshotParts(): SqlIdentifier = SqlIdentifier(IndexedSnapshot(parts.toList()))

internal fun String.isTemplateName(): Boolean =
    length in 1..MAX_NAME_LENGTH && all { it.isLetterOrDigit() || it == '_' || it == '@' }

private fun SqlIdentifier.simpleParts(): Boolean = parts.size in 1..MAX_SIMPLE_IDENTIFIER_PARTS && parts.all { it.isTemplateName() }

/** Column alias lists and temporal table expressions require normal statement rendering. */
internal fun SqlTable.Ident.snapshot(): SqlTable.Ident? {
    if (periodForMode != null || matchRecognize != null || sample != null) return null
    if (!identifier.simpleParts()) return null
    if (alias == null && identifier.isFrozenLabel(name)) return this
    val frozenAlias = alias?.let {
        if (!it.alias.isTemplateName() || !it.identifier.simpleParts()) return null
        SqlTableAlias(it.alias, identifier = it.alias.snapshotIdentifier(), columnIdentifiers = emptyList())
    }
    val frozenName = identifier.snapshotParts()
    return SqlTable.Ident(frozenName.canonical, frozenAlias, identifier = frozenName)
}

/**
 * Reconstruct identifiers so mutable part lists owned by the caller cannot escape.
 * Ordinary columns must match their declared table and column spellings. Source references
 * have no separate spellings, so copy their complete identifier parts instead.
 */
internal fun SqlExpr.snapshotReference(): SqlExpr? = when (this) {
    is SqlExpr.Column -> if (columnName.isTemplateName() && tableName?.isTemplateName() != false) {
        val table = tableName
        val frozenTable = if (table == null) qualifier == null else qualifier?.isFrozenLabel(table) == true
        if (frozenTable && identifier.isFrozenLabel(columnName)) this else snapshotColumn(table, columnName)
    } else null
    is SqlExpr.SourceColumn -> if (identifier.simpleParts() && qualifier?.simpleParts() != false) {
        SqlExpr.SourceColumn(identifier.snapshotParts(), qualifier?.snapshotParts())
    } else null
    else -> null
}

private fun SqlExpr.snapshotParameter(): SqlExpr.Parameter? {
    val placeholder = this as? SqlExpr.Parameter ?: return null
    return when (val parameter = placeholder.parameter) {
        is SqlParameter.Named -> placeholder.takeIf { parameter.name.isTemplateName() }
        // SlotRef contains only stable compiler identity. Its value and field metadata live
        // in the per-execution slot bindings and are never captured by the shared template.
        is SqlParameter.SlotRef -> placeholder
        is SqlParameter.Positional -> null
    }
}

/**
 * Only built-in operators and placeholders may enter a shared predicate. Values, literal
 * SQL, custom tokens and subqueries take the ordinary route. Bound depth prevents copying
 * an arbitrarily large predicate on a miss.
 */
internal fun SqlExpr.snapshotPredicate(depth: Int = MAX_PREDICATE_DEPTH): SqlExpr? {
    if (depth == 0) return null
    return when (this) {
        is SqlExpr.Parameter -> snapshotParameter()
        // These are the only two literal forms of the ORM's active-row predicate.
        is SqlExpr.BooleanLiteral -> this
        is SqlExpr.NumberLiteral -> takeIf { it == SqlExpr.NumberLiteral("0") }
        is SqlExpr.Binary -> {
            if (operator is SqlBinaryOperator.UnsafeCustom) return null
            // Preserve identity up the tree only when both children proved immutable.
            // A mutable child still rebuilds every ancestor on its path to the root.
            val lhs = left.snapshotPredicate(depth - 1) ?: return null
            // IS [NOT] NULL is structural. Keep a nullable bound comparison
            // distinct, since replacing its parameter would change SQL truth values.
            val rhs = if (operator is SqlBinaryOperator.Is && right === SqlExpr.NullLiteral) {
                SqlExpr.NullLiteral
            } else {
                right.snapshotPredicate(depth - 1) ?: return null
            }
            if (lhs === left && rhs === right) this else copy(left = lhs, right = rhs)
        }
        is SqlExpr.Between -> copy(
            expr = expr.snapshotReference() ?: return null,
            start = start.snapshotParameter() ?: return null,
            end = end.snapshotParameter() ?: return null
        )
        is SqlExpr.In -> snapshotMembership()
        else -> snapshotReference()
    }
}

/**
 * A cascade binds one named placeholder per parent key. Freeze their order, count and
 * expansion flags, never the parent values. A single expanding parameter still leaves
 * the collection size to JDBC. Larger lists use the unrestricted syntax renderer.
 */
private fun SqlExpr.In.snapshotMembership(): SqlExpr.In? {
    val values = `in` as? SqlInRightOperand.Values ?: return null
    if (values.items.size !in 1..MAX_MEMBERSHIP_PARAMETERS) return null
    val parameters = values.items.map { it.snapshotParameter() ?: return null }
    return copy(
        expr = expr.snapshotReference() ?: return null,
        `in` = SqlInRightOperand.Values(IndexedSnapshot(parameters))
    )
}

private const val MAX_SIMPLE_IDENTIFIER_PARTS = 3
