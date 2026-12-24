/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.task.jdbcNullType
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.utils.DataSourceUtil.orDefault

internal object OrmDmlRenderer {
    /**
     * Create the root action directly from the dialect result. The originating operation
     * determines its type, including logical DELETE statements rendered as UPDATE.
     * Both cascaded and standalone execution use the same operation-local parameter snapshot.
     */
    fun <T : KPojo> render(
        context: OrmContext<T>,
        wrapper: KronosDataSourceWrapper?,
        sqlStatement: SqlStatement,
        slots: SqlSlotBindings = context.compiledSqlSlots
    ): KronosAtomicActionTask {
        val dataSource = wrapper.orDefault()
        val renderedSql = renderStatement(
            dataSource = dataSource,
            statement = sqlStatement,
            parameterValues = context.parameterValues(),
            fieldsMap = context.parameterFields(),
            slotBindings = slots.takeUnless { it.isEmpty }
        )
        return KronosAtomicActionTask(
            sql = renderedSql.sql,
            paramMap = renderedSql.parameters,
            operationType = context.operationType,
            statement = sqlStatement,
            stash = if (context.operationType == KOperationType.UPDATE) {
                // DELETE never publishes assignment hints, including when implemented as a logical UPDATE.
                val ordinary = context.jdbcNullParameterTypeHints(renderedSql.parameters.keys)
                var hints: MutableMap<String, Int>? = null
                // JDBC consumes renderer-generated placeholder names, including values
                // converted to null by a codec. Never guess a name from the target field.
                for (occurrence in renderedSql.slotOccurrences) {
                    if (renderedSql.parameters[occurrence.parameterName] != null) continue
                    val binding = slots.binding(occurrence.slotRef, occurrence.occurrenceIndex)
                    val type = binding.field?.jdbcNullType() ?: continue
                    if (hints == null) hints = ordinary.toMutableMap()
                    hints[occurrence.parameterName] = type
                }
                JdbcParameterTypeHints.stashFor(hints ?: ordinary)
            } else mutableMapOf(),
            listParameterOccurrences = renderedSql.listParameterOccurrences
        )
    }
}
