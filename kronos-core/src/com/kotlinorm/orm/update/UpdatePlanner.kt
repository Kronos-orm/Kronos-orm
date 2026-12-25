/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.update

import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.statement.mutationTable
import com.kotlinorm.orm.statement.namedAssignment
import com.kotlinorm.orm.statement.activeRowPredicate
import com.kotlinorm.orm.statement.OrmContext
import com.kotlinorm.orm.statement.ParameterSource
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.codec.PreparedValue
import com.kotlinorm.utils.codec.PreparedValueKind
import kotlin.reflect.typeOf

/** Stateless planning keeps strategy decisions local to the current mutation and preview. */
internal object UpdatePlanner {
    /**
     * Apply policies to a single statement snapshot. A second preview must not see
     * the previous generated version increment as a user assignment or append a
     * second active-row guard. Preserve pair identity for the surviving SET slots.
     */
    fun plan(context: OrmContext<*>, dataSource: KronosDataSourceWrapper): SqlDmlStatement.Update {
        ensureDefaultAssignments(context)
        val table = mutationTable(context.tableName)
        val assignments = context.setPairs.toList()
        val predicate = context.where
        if (context.createTimeStrategy == null && context.updateTimeStrategy == null &&
            context.logicDeleteStrategy == null && context.optimisticLockStrategy == null) {
            return SqlDmlStatement.Update(table, assignments, predicate)
        }
        return try {
            applyStrategies(context, dataSource)
            SqlDmlStatement.Update(table, context.setPairs.toList(), context.where)
        } finally {
            context.setPairs.clear()
            context.setPairs.addAll(assignments)
            context.where = predicate
        }
    }

    private fun ensureDefaultAssignments(context: OrmContext<*>) {
        if (context.setPairs.isNotEmpty()) return
        // The default path is a full-entity update. Walk metadata directly so it
        // does not allocate an intermediate filtered list for every invocation.
        for (field in context.allFields) {
            if (!field.isColumn) continue
            val parameterName = "${field.name}New"
            context.bind(parameterName, context.sourceValues[field.name], field, ParameterSource.Assignment)
            context.addOrReplaceSetPair(field.namedAssignment(parameterName))
        }
    }

    /**
     * Resolve fresh policy values after user assignments. Only eligible fields survive
     * the planner. A conflicting optimistic version is rejected before rendering.
     */
    private fun applyStrategies(context: OrmContext<*>, dataSource: KronosDataSourceWrapper) {
        context.createTimeStrategy?.field?.let { field ->
            context.removeSetPair(field.columnName)
            context.parameterBindings.remove("${field.name}New")
        }

        context.updateTimeStrategy?.execute(true) { field, value ->
            val parameterName = "${field.name}New"
            context.bind(parameterName, value, field, ParameterSource.Strategy)
            context.addOrReplaceSetPair(field.namedAssignment(parameterName))
        }

        if (context.logicEnabled != false) {
            context.logicDeleteStrategy?.execute(defaultValue = false) { field, _ ->
                context.removeSetPair(field.columnName)
                context.parameterBindings.remove("${field.name}New")
                context.andWhere(field.activeRowPredicate(dataSource))
            }
        } else if (context.restoreLogicDeleteOnUpdate) {
            context.logicDeleteStrategy?.execute(defaultValue = false) { field, _ ->
                val parameterName = "${field.name}New"
                context.bind(parameterName, false, field, ParameterSource.Strategy)
                context.addOrReplaceSetPair(field.namedAssignment(parameterName))
            }
        }

        context.optimisticLockStrategy?.execute { field, _ ->
            val targetName = SqlIdentifier.of(field.columnName).canonical
            if (context.setPairs.any { (it.target as? SqlAssignmentTarget.Column)?.identifier?.canonical == targetName }) {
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
            context.addOrReplaceSetPair(field.namedAssignment(parameterName, increment = true))
        }
    }
}
