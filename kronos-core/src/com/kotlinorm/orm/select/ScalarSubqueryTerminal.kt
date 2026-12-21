/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable

/** A projection terminal bounds the SQL result without executing or mutating its source. */
internal enum class ScalarSubqueryTerminal {
    NONE, FIRST_OR_NULL, FIND;

    /** Keep ordering and offsets in the same query block as the row bound. */
    fun applyTo(query: SqlQuery): SqlQuery = when (this) {
        NONE -> query
        FIRST_OR_NULL -> query.firstRow()
        FIND -> (query.inlineFindPredicate() ?: query).firstRow()
    }
}

private fun SqlQuery.firstRow(): SqlQuery = when (this) {
    is SqlQuery.Select -> copy(limit = limit.taking(1))
    is SqlQuery.Set -> copy(limit = limit.taking(1))
    is SqlQuery.Values -> copy(values = values.take(1))
    is SqlQuery.With -> copy(query = query.firstRow())
}

/**
 * Generic filter creates SELECT q.x FROM (source) q WHERE q.x = ?. H2 cannot
 * resolve a correlated reference inside that derived table. For a direct column
 * the predicate can run in the source block, preserving its original ordering.
 * Keep the boundary when filtering earlier would change the rows or their values.
 */
private fun SqlQuery.inlineFindPredicate(): SqlQuery.Select? {
    val outer = this as? SqlQuery.Select ?: return null
    val derived = outer.from.singleOrNull() as? SqlTable.Subquery ?: return null
    val inner = derived.query as? SqlQuery.Select ?: return null
    if (inner.limit != null || inner.groupBy != null || inner.having != null || inner.window.isNotEmpty() ||
        inner.qualify != null || inner.quantifier != null || inner.lock != null
    ) return null

    // Only the single projected column has a known binding in both scopes.
    val item = inner.select.singleOrNull() as? SqlSelectItem.Expr ?: return null
    val column = item.expr as? SqlExpr.Column ?: return null
    val alias = derived.alias?.alias ?: return null
    val output = item.alias ?: column.columnName
    val predicate = outer.where ?: return inner
    val binding = FindColumnBinding(alias, output, column)
    val condition = binding.rewriteExpr(predicate)
    if (!binding.valid) return null
    return inner.copy(where = inner.where?.let { SqlExpr.Binary(it, SqlBinaryOperator.And, condition) } ?: condition)
}

/** Reject unknown columns and nested scopes instead of carrying a dangling derived alias. */
private class FindColumnBinding(
    val alias: String,
    val output: String,
    val source: SqlExpr.Column
) : SqlNodeRewriter {
    var valid = true
        private set

    override fun rewriteExpr(expr: SqlExpr): SqlExpr {
        if (expr !is SqlExpr.Column) return super.rewriteExpr(expr)
        if (expr.tableName == alias && expr.columnName == output) return source
        valid = false
        return expr
    }

    override fun rewriteQuery(query: SqlQuery): SqlQuery {
        valid = false
        return query
    }
}
