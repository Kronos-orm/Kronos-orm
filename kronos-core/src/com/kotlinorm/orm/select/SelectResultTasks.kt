/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.KronosQueryTask.Companion.toKronosQueryTask
import com.kotlinorm.database.renderForCore
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeSelectClause
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.reflect.KType

/**
 * Construct one fresh task. An immediate read can supply its final logical
 * type and descriptor now, so no replacement task or repeated label checks
 * are needed. Always derive column metadata from the live selection.
 */
internal fun SelectClause<*, *, *>.newQueryTask(
    dataSource: KronosDataSourceWrapper,
    resultType: KType,
    targetTypeInfo: StaticTypeInfo?
): KronosQueryTask {
    // Only a caller exporting a plan needs the extra container and writable slot copy.
    val bindings = context.snapshotBindings(forRender = true)
    val query = SelectPlanner(context).planStatement(dataSource, bindings, totalCount = false)
    // Resolve the live dialect and apply codecs in the same renderer used by the public API.
    val rendered = query.renderForCore(
        dataSource, bindings.values, bindingFields(bindings.fields), bindings.boundSlots, parametersArePrepared = false
    )
    val root = resultTask(query, rendered, resultType, targetTypeInfo)
    // Keep the normal task wrapper and event hooks even without a relation loader.
    return if (context.cascadeEnabled) attachCascade(root) else root.toKronosQueryTask()
}

/**
 * Capture mapping metadata only after the renderer and its codecs have run.
 * Keep task construction independent of query planning so the two routines
 * can warm up separately. Every invocation still gets its own task and stash.
 */
private fun SelectClause<*, *, *>.resultTask(
    query: SqlQuery.Select,
    rendered: RenderedSql,
    resultType: KType,
    targetTypeInfo: StaticTypeInfo?
): KronosAtomicQueryTask =
    KronosAtomicQueryTask(
        sql = rendered.sql,
        paramMap = rendered.parameters,
        operationType = KOperationType.SELECT,
        statement = query,
        targetType = resultType,
        targetTypeInfo = targetTypeInfo,
        resultColumns = taskColumns(),
        listParameterOccurrences = rendered.listParameterOccurrences
    )

/** A scalar can hand its label and live field to the mapper without a temporary index. */
private fun SelectClause<*, *, *>.taskColumns() = if (context.selectAll) {
    resultColumns(emptyMap(), context.defaultSelectColumns, null)
} else {
    val scalar = context.scalarOutput
    resultColumns(if (scalar == null) context.selectedFieldsByOutputName else emptyMap(), emptyList(), scalar)
}

/** Only cascade-enabled reads inspect allowed fields, relations and the selected property set. */
private fun SelectClause<*, *, *>.attachCascade(root: KronosAtomicQueryTask): KronosQueryTask =
    CascadeSelectClause.buildForSelection(
        context.cascadeAllowed,
        pojo,
        root,
        if (context.selectAll) context.defaultSelectFields else context.selectedFields,
        context.cascadeFields,
        context.operationType,
        context.cascadeSelectedProps.orEmpty()
    )

/** Explicit parameters take precedence, including aliases contributed by a nested query. */
internal fun SelectClause<*, *, *>.bindingFields(parameterFields: Map<String, Field>): Map<String, Field> = when {
    parameterFields.isEmpty() -> context.fieldMap
    context.fieldMap.isEmpty() -> parameterFields
    else -> BindingFields(context.fieldMap, parameterFields)
}

/**
 * A range predicate can bind two parameters against a model with dozens of aliases.
 * Resolve each spelling against both maps before fieldForParameter tries the next
 * suffix. The renderer only calls get, so it never needs to copy the alias table.
 */
private class BindingFields(
    private val source: Map<String, Field>,
    private val parameters: Map<String, Field>
) : AbstractMap<String, Field>() {
    override fun get(key: String): Field? = parameters[key] ?: source[key]
    override val entries get() = (source + parameters).entries
}
