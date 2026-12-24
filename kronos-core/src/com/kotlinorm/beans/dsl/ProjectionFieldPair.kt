/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.beans.dsl

/**
 * Two different output labels, such as the arguments of Parent(id, name).
 * Labels belong to the query, fields retain their current conversion policies.
 * Never attach this view to a shared syntax node.
 */
internal class ProjectionFieldPair(
    val firstLabel: String,
    val firstField: Field,
    val secondLabel: String,
    val secondField: Field
) : AbstractMap<String, Field>() {
    override val size: Int get() = 2
    override fun containsKey(key: String): Boolean = key == firstLabel || key == secondLabel
    override fun get(key: String): Field? = when (key) {
        firstLabel -> firstField
        secondLabel -> secondField
        else -> null
    }

    /** Dynamic callbacks and wider projections can still iterate in projection order. */
    override val entries get() = buildMap {
        put(firstLabel, firstField)
        put(secondLabel, secondField)
    }.entries

    /** Custom equality or repeated physical fields retain ordinary set construction. */
    fun asFieldSet(): Set<Field> =
        if (firstField::class == Field::class && secondField::class == Field::class && firstField != secondField) {
            SelectedPair(firstField, secondField)
        } else {
            linkedSetOf(firstField, secondField)
        }

    /**
     * Keep the membership semantics of the previous LinkedHashSet if a caller
     * later edits an alias, a column name or a table name. Ordinary planning
     * only needs contains. Traversal is reserved for cascades and copies.
     */
    private class SelectedPair(private val first: Field, private val second: Field) : AbstractSet<Field>() {
        private val firstHash = first.hashCode()
        private val secondHash = second.hashCode()
        override val size: Int get() = 2
        override fun iterator(): Iterator<Field> = listOf(first, second).iterator()
        override fun contains(element: Field): Boolean {
            val hash = element.hashCode()
            return (firstHash == hash && element == first) || (secondHash == hash && element == second)
        }
    }
}
