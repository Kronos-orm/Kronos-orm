/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.statement

import com.kotlinorm.beans.task.JdbcParameterTypeHints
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
        sqlStatement: SqlStatement
    ): KronosAtomicActionTask {
        val dataSource = wrapper.orDefault()
        val renderedSql = renderStatement(
            dataSource = dataSource,
            statement = sqlStatement,
            parameterValues = context.parameterValues(),
            fieldsMap = context.parameterFields()
        )
        // Preserve the existing UPDATE-only stash contract for nullable assignments.
        val hints = context.jdbcNullParameterTypeHints(renderedSql.parameters.keys)
        return KronosAtomicActionTask(
            sql = renderedSql.sql,
            paramMap = renderedSql.parameters,
            operationType = context.operationType,
            statement = sqlStatement,
            stash = if (context.operationType == KOperationType.UPDATE) {
                JdbcParameterTypeHints.stashFor(hints)
            } else mutableMapOf(),
            listParameterOccurrences = renderedSql.listParameterOccurrences
        )
    }
}
