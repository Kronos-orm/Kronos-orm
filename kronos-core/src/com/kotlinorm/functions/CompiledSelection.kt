/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.database.snapshotIdentifier
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope

/**
 * Record an argument-free SQL projection such as count().alias("total"). The function
 * has no row references to rebind. Cache the SQL expression and its label together,
 * leaving duplicate-label resolution to each query's own projection list.
 */
fun compiledProjectNullaryFunction(
    scope: KTableForSelect<*>,
    name: String,
    alias: String,
    callSiteId: String
): Any? {
    val item = CompiledSqlAstCache.getOrBuild(callSiteId, NULLARY_PROJECTION_SHAPE, alias, name) {
        compiledNullaryProjection(name, alias)
    }
    scope.recordSelectItem(item)
    return null
}

private const val NULLARY_PROJECTION_SHAPE = 0x0001_0008L

/**
 * Build only the immutable syntax of a call such as count().alias("total"). A JVM
 * file initializer may run before Kronos starts, so do not read a row, naming policy
 * or active session here. Even rand() still executes in the database on every query.
 */
@PublishedApi
internal fun compiledNullaryProjection(name: String, alias: String): SqlSelectItem.Expr {
    val output = alias.ifEmpty { name.lowercase() }
    // Use a detached identifier at the origin. A mutable identifier would
    // force the planner to copy the function and invalidate identity matches.
    val builtin = SqlBuiltinFunction.fromDslName(name)
    val expression = if (builtin == null) namedFunctionExpression(name, emptyList())
    else SqlExpr.Function(builtin.standardSqlName.snapshotIdentifier(), builtinFunction = builtin)
    return SqlSelectItem.Expr(
        expr = expression,
        alias = output,
        metadata = SqlSelectItemAliasMetadata(
            outputName = output,
            expression = expression,
            scope = SqlSelectItemSourceScope.Aggregate
        )
    )
}
