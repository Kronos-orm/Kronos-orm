/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForReference
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.filter
import com.kotlinorm.orm.select.ScalarSubqueryTerminal
import com.kotlinorm.types.ToFilter

/** Keep shared model metadata immutable while giving this field its actual query source. */
internal fun Field.forSource(owner: KPojo): Field {
    val sourceTable = SourceIdentityScope.resolveTableName(owner, tableName)
    return if (sourceTable == tableName) this else copy(tableName = sourceTable)
}

/** Expand the source in metadata order, preserving aliases of individual joined sources. */
fun compiledExcept(scope: KTableForSelect<*>, owner: KPojo, vararg excluded: String): Any? {
    for (field in owner.__columns) {
        if (!field.isColumn || field.name in excluded) continue
        scope.addField(field.forSource(owner))
    }
    return null
}

/** Render a plain aliased Kotlin value as a typed SQL literal, including nullable values. */
fun compiledProjectValue(scope: KTableForSelect<*>, value: Any?, alias: String): Any? {
    scope.addFunction(KronosFunctionExpressions.conditional("VALUE", listOf(value)).alias(alias))
    return null
}

fun compiledSubquery(scope: KTableForSelect<*>, query: KSelectable<*>, alias: String): Any? {
    scope.addScalarSubquery(query, alias)
    return null
}

/** Add a nullable scalar subquery restricted to its first result row. */
fun compiledFirstOrNullSubquery(scope: KTableForSelect<*>, query: KSelectable<*>, alias: String): Any? {
    scope.addScalarSubquery(query, alias, ScalarSubqueryTerminal.FIRST_OR_NULL)
    return null
}

/** Build the filtered first-row query inside the surrounding SQL statement. */
@Suppress("UNCHECKED_CAST")
fun compiledFindSubquery(scope: KTableForSelect<*>, query: KSelectable<*>, predicate: Any?, alias: String): Any? {
    val typedQuery = query as KSelectable<KPojo>
    val typedPredicate = predicate as ToFilter<KPojo, Boolean?>
    scope.addScalarSubquery(typedQuery.filter(typedPredicate), alias, ScalarSubqueryTerminal.FIND)
    return null
}

fun compiledCollectReference(scope: KTableForReference<*>, field: Field): Any? {
    scope.addField(field)
    return null
}
