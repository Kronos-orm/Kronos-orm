/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.cascade

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.QueryEvent
import com.kotlinorm.database.renderPreparedForCore
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosValueCodecs
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable
import kotlin.reflect.typeOf

/**
 * Replace a single MySQL integer membership test with an inclusive index range.
 * The caller has already collected a complete page of ascending, distinct parent
 * keys. Verify the actual child bindings too: Kotlin integers alone cannot prove
 * the database stores the same keys. Keep the original plan for filters, hooks
 * and custom conversions, including any installed during query construction.
 */
internal fun KronosQueryTask.compactCascadeRange(
    wrapper: KronosDataSourceWrapper,
    field: Field,
    keys: List<Int>
): KronosQueryTask {
    if (keys.size <= 2 || !field.supportsIntegerRange(wrapper)) return this
    if (beforeQuery != null || afterQuery != null || preparedSqlSlots != null ||
        QueryEvent.beforeQueryEvents.isNotEmpty() || QueryEvent.afterQueryEvents.isNotEmpty()
    ) return this
    val query = atomicTask.statement as? SqlQuery.Select ?: return this
    val membership = query.singleMembership(field) ?: return this
    val items = (membership.`in` as? SqlInRightOperand.Values)?.items ?: return this
    val endpoints = items.validatedEndpoints(keys, atomicTask.paramMap) ?: return this

    // Reuse the resolved column and both original placeholders. Rendering prepared
    // values preserves the routing and result metadata without running a codec twice.
    val range = query.copy(where = SqlExpr.Between(membership.expr, items.first(), items.last()))
    val rendered = range.renderPreparedForCore(wrapper, endpoints)
    return KronosQueryTask(
        atomicTask.copy(
            statement = range,
            sql = rendered.sql,
            paramMap = rendered.parameters,
            listParameterOccurrences = rendered.listParameterOccurrences
        )
    )
}

/** Only a native integer column with unmodified integer binding has no values between adjacent keys. */
private fun Field.supportsIntegerRange(wrapper: KronosDataSourceWrapper): Boolean =
    this::class == Field::class && isColumn && type == KColumnType.INT && kType == typeOf<Int>() &&
        !serializable && dateFormat == null && wrapper.dbType == DBType.Mysql &&
        wrapper.sqlDialect == SqlDialect.MySql && Kronos.codec.mode.useBuiltIns && !KronosValueCodecs.hasUserCodecs()

/** Restrict rewriting to the physical child table with a single unmodified predicate. */
private fun SqlQuery.Select.singleMembership(field: Field): SqlExpr.In? {
    val table = from.singleOrNull() as? SqlTable.Ident ?: return null
    if (table.name != field.tableName || table.alias != null) return null
    val membership = where as? SqlExpr.In ?: return null
    val column = membership.expr as? SqlExpr.Column ?: return null
    return membership.takeIf { !it.withNot && column.columnName == field.columnName }
}

/**
 * Validate every bound value in AST order, independent of map iteration order.
 * A range covers exactly this set only if every original binding remains an Int
 * and no gap, duplicate or wrap-around is introduced by a conversion.
 */
private fun List<SqlExpr>.validatedEndpoints(keys: List<Int>, parameters: Map<String, Any?>): Map<String, Int>? {
    if (size != keys.size || parameters.size != size) return null
    val start = keys.first().toLong()
    val endpoints = linkedMapOf<String, Int>()
    for (index in indices) {
        val item = this[index] as? SqlExpr.Parameter ?: return null
        if (item.expandAsList) return null
        val name = (item.parameter as? SqlParameter.Named)?.name ?: return null
        val value = parameters[name] as? Int ?: return null
        // Widen before addition, so MAX_VALUE followed by MIN_VALUE cannot match.
        if (value != keys[index] || value.toLong() != start + index) return null
        if (index == 0 || index == lastIndex) endpoints[name] = value
    }
    return endpoints
}
