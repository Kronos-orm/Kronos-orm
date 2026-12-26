/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.orm.select.ConstructorQuery
import com.kotlinorm.orm.select.compilerConstructorMapper
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Keep a joined constructor projection inside the same JOIN scope until execution.
 * For example, `leftJoin { a.id == b.owner }.select { Card(a.id, b.name) }`
 * binds each column to its original row. The generated mapper reads the nullable
 * right-hand value by position, so duplicate column names need no property lookup.
 */
class JoinedConstructorSelectClause<T : KPojo, R : Any> @PublishedApi internal constructor(
    internal override val query: JoinedSelectQuery<T, KPojo, T>,
    private val resultType: KType,
    mapper: (KronosRow) -> R
) : ConstructorQuery<R>(mapper), JoinResult {
    init {
        // A relation may append hidden keys to the projection. Neither the
        // relation nor those keys can contribute a scalar constructor argument.
        require(query.context.selectedFields.all { it.isColumn }) { "Constructor arguments must be SQL expressions" }
        query.cascade(false)
    }

    override fun build(wrapper: KronosDataSourceWrapper?): KronosQueryTask =
        query.buildForResult(wrapper, resultType)

    fun where(condition: ToFilter<T, Boolean?>? = null) = apply { query.where(condition) }
    fun by(fields: ToSelect<T, Any?>) = apply { query.by(fields) }
    fun groupBy(fields: ToSelect<T, Any?>) = apply { query.groupBy(fields) }
    fun having(condition: ToFilter<T, Boolean?>) = apply { query.having(condition) }
    fun orderBy(fields: ToSort<T, Any?>) = apply { query.orderBy(fields) }
    fun orderByDesc(fields: ToSort<T, Any?>) = apply { query.orderByDesc(fields) }
    fun distinct() = apply { query.distinct() }
    fun take(count: Int) = apply { query.take(count) }
    fun skip(count: Int) = apply { query.skip(count) }

    /** Keep the DTO mapper on this receiver while the underlying query owns the bounds. */
    @PublishedApi
    internal fun bindLiteralLimit(page: SqlLimit, skipFirst: Boolean) =
        apply { query.bindLiteralLimit(page, skipFirst) }

    fun db(vararg databaseOfSources: Pair<KPojo, String>) = apply { query.db(*databaseOfSources) }
    fun patch(vararg pairs: Pair<String, Any?>) = apply { query.patch(*pairs) }
    fun lock(lock: SqlLock? = SqlLock.Update()) = apply { query.lock(lock) }
}

/**
 * The compiler keeps the complete join state, including outer joins and derived
 * tables, on this receiver. Resolve SQL labels from explicit projection fields
 * only. A DTO has no implicit KPojo columns or entity factory.
 */
@PublishedApi
internal inline fun <reified T : KPojo, reified R : Any> JoinSource<T, *>.selectConstructorProjection(
    noinline fields: ToSelect<T, Any?>,
    noinline mapper: (KronosRow) -> R
): JoinedConstructorSelectClause<T, R> {
    // The original root remains the receiver for subsequent conditions and ordering.
    val query = createJoinedSelectQuery<KPojo, T>(
        projectionType = typeOf<KPojo>(),
        nullableProjectionType = typeOf<KPojo?>(),
        contextPojo = joinState.root,
        fields = requireNotNull(fields)
    )
    return JoinedConstructorSelectClause(query, typeOf<R>(), compilerConstructorMapper(mapper))
}
