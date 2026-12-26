/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.compiler.utils

/** The optional last edge is determined by the resolved declaration, never by the host OS. */
internal enum class ScalarDescriptorShape { COMMON, SERIALIZABLE }

/**
 * Check exactly the graph represented by Core's generatedScalarTypeInfo. For example,
 * Long? has Number and Comparable<Long>, optionally followed by java.io.Serializable.
 * Reject any extra, missing or reordered parent. Each compiler phase verifies the
 * parent's own nullability, classifier and invariant type arguments using its symbols.
 */
internal inline fun <T> scalarDescriptorShape(
    key: String,
    parents: List<T>,
    matches: (parent: T, expectedKey: String, invariantArgument: String?) -> Boolean
): ScalarDescriptorShape? {
    var position = 0
    when (key) {
        "kotlin.Byte", "kotlin.Short", "kotlin.Int", "kotlin.Long", "kotlin.Float", "kotlin.Double" -> {
            if (parents.isEmpty() || !matches(parents[position++], "kotlin.Number", null)) return null
        }
        "kotlin.Boolean", "kotlin.Char", "kotlin.String" -> Unit
        else -> return null
    }
    // Comparable always refers to the non-null scalar, including for a nullable root.
    if (position >= parents.size || !matches(parents[position++], "kotlin.Comparable", key)) return null
    return scalarDescriptorTail(key, parents, position, matches)
}

/**
 * String alone requires CharSequence after Comparable. The only permitted
 * trailing parent for any scalar is the platform's Serializable marker.
 */
private inline fun <T> scalarDescriptorTail(
    key: String,
    parents: List<T>,
    start: Int,
    matches: (parent: T, expectedKey: String, invariantArgument: String?) -> Boolean
): ScalarDescriptorShape? {
    var position = start
    if (key == "kotlin.String") {
        if (position >= parents.size || !matches(parents[position++], "kotlin.CharSequence", null)) return null
    }
    if (position == parents.size) return ScalarDescriptorShape.COMMON
    if (position != parents.lastIndex || !matches(parents[position], "java.io.Serializable", null)) return null
    return ScalarDescriptorShape.SERIALIZABLE
}
