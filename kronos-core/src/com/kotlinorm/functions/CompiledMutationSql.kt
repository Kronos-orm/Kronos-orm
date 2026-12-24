/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.reflect.KType
import com.kotlinorm.syntax.expr.SqlExpr

/** Record a compiled scalar assignment using a cached, value-free SQL parameter node. */
fun <T> compiledSetSlot(
    scope: KTableForSet<*>,
    callSiteId: String,
    field: Field,
    value: T,
    sourceType: KType?,
    sourceTypeInfo: StaticTypeInfo?
): T {
    val parameter = CompiledSqlAstCache.parameterSlot(callSiteId, 0)
    scope.setCompiledSlot(field, parameter, SqlSlotBinding(value, field, sourceType, sourceTypeInfo))
    return value
}

/** Preserve the resolved source qualifier, including unqualified derived output labels. */
fun compiledInsertColumn(callSiteId: String, field: Field): SqlExpr.Column =
    CompiledSqlAstCache.column(callSiteId, 0L, field.tableName.takeIf { it.isNotBlank() }, field.columnName)

/** Execution-local cell. The target field is known only after default/identity policies run. */
internal class InsertSlot(val parameter: SqlExpr.Parameter, val value: Any, val sourceType: KType)

/** Keep null cells as SQL NULL so matrix type inference sees the original branch shape. */
fun compiledInsertSlot(callSiteId: String, value: Any?, sourceType: KType): Any? =
    value?.let { InsertSlot(CompiledSqlAstCache.parameterSlot(callSiteId, 0), it, sourceType) }
