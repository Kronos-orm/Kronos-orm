/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.delete

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.statement.namedAssignment
import com.kotlinorm.orm.statement.activeRowPredicate
import com.kotlinorm.orm.statement.OrmContext
import com.kotlinorm.orm.statement.ParameterSource
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.codec.PreparedValue
import com.kotlinorm.utils.codec.PreparedValueKind
import kotlin.reflect.typeOf

/** Stateless planning keeps strategy decisions local to the current mutation and preview. */
internal object DeletePlanner {
    fun plan(context: OrmContext<*>, dataSource: KronosDataSourceWrapper): SqlDmlStatement =
        if (context.logicEnabled ?: (context.logicDeleteStrategy?.enabled == true)) {
            buildLogicDeleteUpdate(context, dataSource)
        } else {
            DeleteAst.statement(context.tableName, context.where)
        }

    /** Refresh all strategy values before checking whether the SQL structure can be reused. */
    private fun buildLogicDeleteUpdate(context: OrmContext<*>, dataSource: KronosDataSourceWrapper): SqlDmlStatement {
        val updateSetPairs = ArrayList<SqlUpdateSetPair>(LOGICAL_DELETE_ASSIGNMENTS)

        fun bindStrategyField(field: Field, value: Any?) {
            val parameterName = "${field.name}New"
            context.bind(parameterName, value, field, ParameterSource.Strategy)
            updateSetPairs += field.namedAssignment(parameterName)
        }

        context.updateTimeStrategy?.execute(true) { field, value -> bindStrategyField(field, value) }
        context.logicDeleteStrategy?.execute(defaultValue = true) { field, _ ->
            bindStrategyField(field, true)
        }

        context.optimisticLockStrategy?.execute { field, _ ->
            val targetName = SqlIdentifier.of(field.columnName).canonical
            if (updateSetPairs.any { (it.target as? SqlAssignmentTarget.Column)?.identifier?.canonical == targetName }) {
                throw IllegalArgumentException("The version field cannot be updated manually.")
            }
            val parameterName = "${field.name}2PlusNew"
            context.bind(
                parameterName,
                PreparedValue(
                    value = 1,
                    sourceType = typeOf<Int>(),
                    kind = PreparedValueKind.READY_DATABASE_VALUE
                ),
                field,
                ParameterSource.Strategy
            )
            updateSetPairs += field.namedAssignment(parameterName, increment = true)
        }

        var active: SqlExpr? = null
        context.logicDeleteStrategy?.execute(defaultValue = false) { field, _ ->
            active = field.activeRowPredicate(dataSource)
        }
        return DeleteAst.statement(context.tableName, context.where, updateSetPairs, active)
    }
}

// Timestamp, deletion marker and optimistic version.
private const val LOGICAL_DELETE_ASSIGNMENTS = 3
