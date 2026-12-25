/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax

import kotlin.jvm.JvmInline

/**
 * Structured SQL identifier used when a name needs database/schema/table qualification.
 *
 * Existing syntax nodes may expose simple string fields for ergonomic construction. New code should
 * prefer this type when a name may contain more than one identifier part.
 */
@JvmInline
value class SqlIdentifier(
    val parts: List<String>
) : SqlNode {
    init {
        require(parts.isNotEmpty()) { "SQL identifier requires at least one part." }
        // Column and table labels normally have one part. Avoid creating a validation iterator.
        val valid = if (parts.size == 1) parts[0].isNotBlank() else parts.all { it.isNotBlank() }
        require(valid) { "SQL identifier parts must not be blank." }
    }

    val last: String get() = parts.last()

    /** Read the current parts on every access because the constructor accepts a caller-owned list. */
    val canonical: String get() = if (parts.size == 1) parts[0] else parts.joinToString(".")

    companion object {
        /** A single SQL label stays one part even when it contains dots. Avoid the vararg array. */
        fun of(part: String): SqlIdentifier = SqlIdentifier(listOf(part))

        fun of(vararg parts: String): SqlIdentifier = SqlIdentifier(parts.toList())

        fun of(parts: Iterable<String>): SqlIdentifier = SqlIdentifier(parts.toList())
    }
}
