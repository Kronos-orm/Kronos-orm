/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.compiler.backend.transformers

import com.kotlinorm.compiler.backend.generators.StaticQueryFields
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol

// Bound recursive IR visitors independently of the class initializer's size budget.
// A depth of zero represents a single comparison. The largest accepted balanced
// tree contains 192 leaves and 191 connectives.
internal const val MAX_STATIC_PREDICATE_DEPTH = 64
internal const val MAX_STATIC_PREDICATE_LEAVES = StaticQueryFields.MAX_INITIALIZER_UNITS

/**
 * Compile-time descriptions of closed syntax trees. A range stores its operators
 * and slot names. Values still arrive at execution time. Only literal pagination
 * can embed numbers, never a variable, entity instance or captured expression.
 */
internal sealed interface StaticQueryAst {
    data class Comparison(
        val table: String,
        val column: String,
        val operator: IrClassSymbol,
        val site: String?,
        val parameter: String?
    ) : StaticQueryAst

    data class Pair(
        val left: Comparison,
        val connective: IrClassSymbol,
        val right: Comparison
    ) : StaticQueryAst

    /** Keep the exact parenthesization of mixed AND/OR expressions through lowering. */
    data class Logical(
        val left: StaticQueryAst,
        val connective: IrClassSymbol,
        val right: StaticQueryAst
    ) : StaticQueryAst

    data class Membership(
        val table: String,
        val column: String,
        val parameter: String,
        val negated: Boolean
    ) : StaticQueryAst

    /** A missing offset and an explicit skip(0) have different SQL shapes. */
    data class Limit(val count: Int?, val offset: Int?) : StaticQueryAst

    data class Group(val column: String) : StaticQueryAst
    data class Order(val column: String, val descending: Boolean) : StaticQueryAst
    data class Projection(val column: String, val name: String) : StaticQueryAst
    data class UnaryProjection(val functionName: String, val column: String, val alias: String) : StaticQueryAst
    /** Only a complete standalone list can share label validation across executions. */
    data class NullaryProjection(
        val functionName: String,
        val alias: String,
        val standalone: Boolean = false
    ) : StaticQueryAst
}
