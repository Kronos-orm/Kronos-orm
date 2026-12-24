/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.task.jdbcNullType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.types.ToFilter
import com.kotlinorm.utils.copySourceValues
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
    val sourceValues: Map<String, Any?> = pojo.toDataMap()
) {
    // A slot-only predicate needs no named bindings and DELETE never needs a SET list.
    private var named: MutableMap<String, ParameterBinding>? = null
    val parameterBindings: MutableMap<String, ParameterBinding>
        get() = named ?: LinkedHashMap<String, ParameterBinding>(INITIAL_BINDING_CAPACITY).also { named = it }
    /** FIR-compiled WHERE slots remain execution-local for this one DML operation. */
    internal val compiledSqlSlots = SqlSlotBindings()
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
    private var assignments: MutableList<SqlUpdateSetPair>? = null
    val setPairs: MutableList<SqlUpdateSetPair>
        get() = assignments ?: ArrayList<SqlUpdateSetPair>(1).also { assignments = it }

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
        filter.sourceValues = sourceValues.copySourceValues()
        filter.operationType = operationType
        condition(filter, pojo)

        // Distinguish an invalid callback from a compiled, deliberately omitted predicate.
        filter.requireMutationCondition()
        val expression = filter.sqlExpr ?: return
        // Copy slot values only after a predicate was accepted. A deliberately omitted or
        // rejected callback must not leak a compiled value into the eventual DML task.
        andWhere(compiledSqlSlots.importExpression(expression, filter.compiledSqlSlots))
        // Slot-only ranges never need to instantiate the public mutable named maps.
        for ((name, value) in filter.capturedValues) {
            bind(name, value, filter.capturedFields[name], ParameterSource.Condition)
        }
    }

    /** Slot-only mutations carry all values in the slot scope and need no named map. */
    fun parameterValues(): Map<String, Any?> {
        if (named.isNullOrEmpty()) return emptyMap()
        return buildMap(parameterBindings.size) {
            for (binding in parameterBindings.values) put(binding.name, binding.value)
        }
    }

    /** Subqueries and cascades append parameters, so create their writable copy only once. */
    fun mutableParameterValues(): MutableMap<String, Any?> {
        val result = LinkedHashMap<String, Any?>(parameterBindings.size)
        for (binding in parameterBindings.values) result[binding.name] = binding.value
        return result
    }

    /** Snapshot bindings in declaration order without allocating a Pair per SQL parameter. */
    fun parameterValues(vararg sources: ParameterSource): Map<String, Any?> =
        buildMap(parameterBindings.size) {
            for (binding in parameterBindings.values) {
                if (sources.isEmpty() || binding.source in sources) put(binding.name, binding.value)
            }
        }

    /** Preserve aliases from metadata while giving explicit assignment and range fields precedence. */
    fun parameterFields(): Map<String, Field> {
        if (named.isNullOrEmpty()) return fieldMap
        // A by() condition often uses the metadata's exact field instance. Copy only
        // when a synthetic parameter or an override actually adds a different mapping.
        if (parameterBindings.values.none { it.field != null && fieldMap[it.name] !== it.field }) return fieldMap
        return buildMap(fieldMap.size + parameterBindings.size) {
            putAll(fieldMap)
            for (binding in parameterBindings.values) {
                binding.field?.let { put(binding.name, it) }
            }
        }
    }

    /**
     * Bind a setter or patch under the public property name. Only the immutable
     * assignment is shared. A column or SQL expression has no scalar value to bind.
     * Subqueries need their own scope and are materialized by UpdateClause.
     */
    fun assignValue(field: Field, value: Any?, parameterName: String, source: ParameterSource) {
        when (value) {
            is SqlExpr -> set(field, value)
            is KronosFunctionExpr -> set(field, value.expr)
            is Field -> set(field, CompiledSqlAstCache.column("mutation_operand", 0L, null, value.columnName))
            else -> {
                addOrReplaceSetPair(field.namedAssignment(parameterName))
                bind(parameterName, value, field, source)
            }
        }
    }

    fun addOrReplaceSetPair(pair: SqlUpdateSetPair) {
        val target = pair.target
        if (setPairs.isNotEmpty() && target is SqlAssignmentTarget.Column) {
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
        val items = expressions.iterator()
        if (!items.hasNext()) return
        var combined = items.next()
        while (items.hasNext()) combined = SqlExpr.Binary(combined, SqlBinaryOperator.And, items.next())
        andWhere(combined)
    }

    /** Bind composite keys in selector order, keeping them grouped under any prior predicate. */
    fun bindKeys(keys: Iterable<Field>) {
        var combined: SqlExpr? = null
        for (field in keys) {
            bind(field.name, sourceValues[field.name], field, ParameterSource.Condition)
            val key = field.mutationKey()
            combined = if (combined == null) key else SqlExpr.Binary(combined, SqlBinaryOperator.And, key)
        }
        andWhere(combined)
    }

    fun set(field: Field, value: SqlExpr) {
        addOrReplaceSetPair(
            SqlUpdateSetPair(
                target = field.mutationTarget(),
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
        if (named.isNullOrEmpty()) return emptyMap()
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

private const val INITIAL_BINDING_CAPACITY = 4
