/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.database.physicalSnapshot
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.database.snapshotIdentifier
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.SelectQueryCache
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.utils.databaseBooleanLiteral
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls

/** A routed table is resolved before lookup. Never capture the entity or its metadata. */
internal fun mutationTable(tableName: String): SqlTable.Ident =
    CompiledSqlAstCache.getOrBuild("mutation_table", 0L, null, tableName) {
        SqlTable.Ident(tableName, identifier = tableName.snapshotIdentifier())
    }

/** Reuse the target and parameter together. A strategy's actual value belongs to OrmContext. */
internal fun Field.namedAssignment(name: String, increment: Boolean = false): SqlUpdateSetPair =
    assignment(name, if (increment) SqlBinaryOperator.Plus else null)

/** The same column and parameter can be used with different directions in separate updates. */
internal fun Field.assignment(name: String, operation: SqlBinaryOperator?): SqlUpdateSetPair {
    val shape = when (operation) {
        null -> 0L
        SqlBinaryOperator.Plus -> 1L
        SqlBinaryOperator.Minus -> 2L
        else -> error("Only += and -= are supported for a named arithmetic assignment")
    }
    val column = columnName
    return CompiledSqlAstCache.getOrBuild("mutation_assignment", shape, name, column) {
        val parameter = SqlExpr.Parameter(SqlParameter.Named(name))
        val value = if (operation != null) {
            SqlExpr.Binary(snapshotColumn(null, column), operation, parameter)
        } else parameter
        SqlUpdateSetPair(SqlAssignmentTarget.Column(column.snapshotIdentifier()), value)
    }
}

/** Reuse the complete FIR SET target and placeholder. Binding values remain in UpdateClause. */
internal fun Field.slotAssignment(parameter: SqlExpr.Parameter): SqlUpdateSetPair {
    val slot = parameter.parameter as SqlParameter.SlotRef
    val column = columnName
    return CompiledSqlAstCache.getOrBuild("mutation_set_slot", slot.slotId.toLong(), slot.callSiteId, column) {
        SqlUpdateSetPair(SqlAssignmentTarget.Column(column.snapshotIdentifier()), parameter)
    }
}

/** Native booleans and numeric flags are different SQL, even for the same column. */
internal fun Field.activeRowPredicate(wrapper: KronosDataSourceWrapper): SqlExpr.Binary {
    val column = columnName
    val literal = databaseBooleanLiteral(wrapper, this, false)
    val shape = if (literal is SqlExpr.BooleanLiteral) 1L else 0L
    return CompiledSqlAstCache.getOrBuild("mutation_active_row", shape, null, column) {
        SqlExpr.Binary(snapshotColumn(null, column), SqlBinaryOperator.Equal, literal)
    }
}

/** The by selector keeps Kotlin parameter names independent from physical column naming. */
internal fun Field.mutationKey(): SqlExpr.Binary {
    val parameter = name
    val column = columnName
    return CompiledSqlAstCache.getOrBuild("mutation_key", 0L, parameter, column) {
        SqlExpr.Binary(
            snapshotColumn(null, column),
            SqlBinaryOperator.Equal,
            SqlExpr.Parameter(SqlParameter.Named(parameter))
        )
    }
}

/** Keep the target reusable even when an assignment contains a runtime-dependent subquery. */
internal fun Field.mutationTarget(): SqlAssignmentTarget.Column {
    val column = columnName
    return CompiledSqlAstCache.getOrBuild("mutation_target", 0L, null, column) {
        SqlAssignmentTarget.Column(column.snapshotIdentifier())
    }
}

/** Insert column order is dynamic. Only the individual name placeholder is reusable. */
internal fun Field.mutationParameter(): SqlExpr.Parameter {
    val parameter = name
    return CompiledSqlAstCache.getOrBuild("mutation_parameter", 0L, null, parameter) {
        SqlExpr.Parameter(SqlParameter.Named(parameter))
    }
}

/**
 * Resolve assignment subqueries after parameter renaming and slot import. The target
 * column selects a bucket only. Different routing, filtering or placeholders require
 * an exact match of the entire SELECT. Execution-local pair identity stays independent
 * because a later SET on the same target can replace its slot bindings.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object MutationSubqueries {
    private const val SIZE = 128
    private val expressions = atomicArrayOfNulls<SqlExpr.Subquery>(SIZE)

    /** Reuse the planner snapshot, or freeze a renamed physical query on the first use. */
    fun expression(column: String, query: SqlQuery): SqlExpr.Subquery {
        if (query !is SqlQuery.Select) return SqlExpr.Subquery(query)
        val index = column.hashCode() and (SIZE - 1)
        val previous = expressions.loadAt(index)
        if (previous != null && previous.query == query) return previous

        // Queries with opaque SQL, mutable extension nodes or unknown bindings stay local.
        val frozen = if (SelectQueryCache.owns(query)) query else {
            query.physicalSnapshot() ?: return SqlExpr.Subquery(query)
        }
        val expression = SqlExpr.Subquery(frozen)
        expressions.compareAndSetAt(index, previous, expression)
        return expression
    }
}
