/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.orm.sql.CompiledSqlAstCache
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
        val output = alias.ifEmpty { name.lowercase() }
        val expression = KronosFunctionExpressions.call(name).expr
        SqlSelectItem.Expr(
            expr = expression,
            alias = output,
            metadata = SqlSelectItemAliasMetadata(
                outputName = output,
                expression = expression,
                scope = SqlSelectItemSourceScope.Aggregate
            )
        )
    }
    scope.recordSelectItem(item)
    return null
}

private const val NULLARY_PROJECTION_SHAPE = 0x0001_0008L
