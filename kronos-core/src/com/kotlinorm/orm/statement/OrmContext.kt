/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.task.jdbcNullType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.sql.toSqlExpr
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.types.ToFilter
import com.kotlinorm.utils.fieldForParameter
import kotlin.reflect.KType

internal class OrmContext<T : KPojo>(
    val pojo: T,
    val kType: KType,
    val tableName: String,
    val declaredTableName: String = tableName,
    val operationType: KOperationType,
    val fields: List<Field>,
    val allFields: List<Field> = fields,
    val fieldMap: Map<String, Field>,
    val createTimeStrategy: KronosCommonStrategy? = null,
    val updateTimeStrategy: KronosCommonStrategy? = null,
    val logicDeleteStrategy: KronosCommonStrategy? = null,
    val optimisticLockStrategy: KronosCommonStrategy? = null,
    val sourceValues: Map<String, Any?> = pojo.toDataMap(),
    val parameterBindings: MutableMap<String, ParameterBinding> = linkedMapOf()
) {
    val sourceBinding = SourceBinding(
        tableName = tableName,
        dynamicTableNames = if (declaredTableName.isNotBlank() && declaredTableName != tableName) {
            setOf(declaredTableName)
        } else emptySet(),
        // Callbacks can inspect the complete snapshot even when the physical table is unchanged.
        sourceColumnNames = buildSet(fields.size) {
            for (field in fields) if (field.isColumn) add(field.columnName)
        }
    )
    var cascadeEnabled: Boolean = true
    var cascadeAllowed: Set<Field>? = null
    var logicEnabled: Boolean? = null
    var restoreLogicDeleteOnUpdate: Boolean = false
    var where: SqlExpr? = null
    val setPairs: MutableList<SqlUpdateSetPair> = mutableListOf()

    fun bind(name: String, value: Any?, field: Field?, source: ParameterSource) {
        parameterBindings[name] = ParameterBinding(name, value, field, source)
    }

    /**
     * Capture one write filter on a fresh receiver, independent of earlier by/where calls.
     * The callback can change its own source values without mutating the entity snapshot.
     * Only a successfully captured predicate contributes parameters to this operation.
     */
    fun captureCondition(condition: ToFilter<T, Boolean?>) {
        val filter = KTableForCondition<T>(sourceBinding)
        filter.sourceValues = sourceValues.toMutableMap()
        filter.operationType = operationType
        condition(filter, pojo)

        // Distinguish an invalid callback from a compiled, deliberately omitted predicate.
        filter.requireMutationCondition()
        andWhere(filter.sqlExpr ?: return)
        for ((name, value) in filter.parameterValues) {
            bind(name, value, filter.parameterFields[name], ParameterSource.Condition)
        }
    }

    /** Snapshot bindings in declaration order without allocating a Pair per SQL parameter. */
    fun parameterValues(vararg sources: ParameterSource): Map<String, Any?> =
        buildMap(parameterBindings.size) {
            for (binding in parameterBindings.values) {
                if (sources.isEmpty() || binding.source in sources) put(binding.name, binding.value)
            }
        }

    /** Preserve aliases from metadata while giving explicit assignment and range fields precedence. */
    fun parameterFields(): Map<String, Field> = buildMap(fieldMap.size + parameterBindings.size) {
        putAll(fieldMap)
        for (binding in parameterBindings.values) {
            binding.field?.let { put(binding.name, it) }
        }
    }

    fun valueExpression(value: Any?, parameterName: String): SqlExpr =
        when (value) {
            is SqlExpr -> value
            is KronosFunctionExpr -> value.expr
            is Field -> value.toSqlExpr(false)
            is KSelectable<*> -> SqlExpr.Subquery(value.toSqlQuery())
            else -> SqlExpr.Parameter(SqlParameter.Named(parameterName))
        }

    fun bindValueIfNeeded(parameterName: String, value: Any?, field: Field, source: ParameterSource) {
        if (value !is SqlExpr && value !is KronosFunctionExpr && value !is Field && value !is KSelectable<*>) {
            bind(parameterName, value, field, source)
        }
    }

    fun addOrReplaceSetPair(pair: SqlUpdateSetPair) {
        val target = pair.target
        if (target is SqlAssignmentTarget.Column) {
            setPairs.removeAll { existing ->
                (existing.target as? SqlAssignmentTarget.Column)
                    ?.identifier
                    ?.canonical == target.identifier.canonical
            }
        }
        setPairs += pair
    }

    fun andWhere(expr: SqlExpr?) {
        if (expr == null) return
        where = where?.let { SqlExpr.Binary(it, SqlBinaryOperator.And, expr) } ?: expr
    }

    fun andWhereAll(expressions: Iterable<SqlExpr>) {
        val items = expressions.toList()
        if (items.isEmpty()) return
        andWhere(items.drop(1).fold(items.first()) { left, right ->
            SqlExpr.Binary(left, SqlBinaryOperator.And, right)
        })
    }

    fun set(field: Field, value: SqlExpr) {
        addOrReplaceSetPair(
            SqlUpdateSetPair(
                target = SqlAssignmentTarget.Column(SqlIdentifier.of(field.columnName)),
                value = value
            )
        )
    }

    fun removeSetPair(columnName: String) {
        val canonical = SqlIdentifier.of(columnName).canonical
        setPairs.removeAll { existing ->
            (existing.target as? SqlAssignmentTarget.Column)
                ?.identifier
                ?.canonical == canonical
        }
    }

    /**
     * Allocate type hints only when a rendered null binding has a known JDBC type.
     * Parameters dropped by dialect rendering must not trigger type lookup or leak hints.
     */
    fun jdbcNullParameterTypeHints(parameterNames: Set<String>): Map<String, Int> {
        var hints: MutableMap<String, Int>? = null
        for (binding in parameterBindings.values) {
            if (binding.value != null || binding.name !in parameterNames) continue
            val field = binding.field ?: fieldMap.fieldForParameter(binding.name)
            val type = field?.jdbcNullType() ?: continue
            if (hints == null) hints = linkedMapOf()
            hints[binding.name] = type
        }
        return hints ?: emptyMap()
    }
}

internal data class ParameterBinding(
    val name: String,
    val value: Any?,
    val field: Field?,
    val source: ParameterSource
)

internal enum class ParameterSource {
    Condition,
    Assignment,
    Strategy,
    Patch,
    Renderer
}
