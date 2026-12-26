/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import com.kotlinorm.utils.DataSourceUtil.orDefault
import kotlin.jvm.JvmName
import kotlin.jvm.JvmSynthetic
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Execute a constructor projection through the active cursor supplied by the
 * data source. Plain and joined selects own different SQL planners but share
 * the same row lifetime, event order and empty-result behavior.
 */
abstract class ConstructorQuery<R : Any> internal constructor(
    private val mapper: (KronosRow) -> R
) {
    internal abstract val query: KSelectable<*>

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosQueryTask = build(wrapper)

    /** Inspect the SQL task, including its DTO target type, without executing the mapper. */
    abstract fun build(wrapper: KronosDataSourceWrapper? = null): KronosQueryTask

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toSqlQueryInContext")
    fun toSqlQuery(): SqlQuery = toSqlQuery(wrapper)

    fun toSqlQuery(wrapper: KronosDataSourceWrapper? = null): SqlQuery = query.toSqlQuery(wrapper)

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun toList(): List<R> = toList(wrapper)

    /** Use the standard execution boundary so hooks observe the constructed results. */
    fun toList(wrapper: KronosDataSourceWrapper? = null): List<R> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList(dataSource, mapper)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstInContext")
    fun first(): R = first(wrapper)

    /** Limit the SQL before opening a cursor, respecting a tighter existing bound. */
    fun first(wrapper: KronosDataSourceWrapper? = null): R {
        query.prepareFirstResult()
        val dataSource = wrapper.orDefault()
        return build(dataSource).first(dataSource, mapper)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("firstOrNullInContext")
    fun firstOrNull(): R? = firstOrNull(wrapper)

    /** Empty results never invoke the mapper or attempt to build a placeholder DTO. */
    fun firstOrNull(wrapper: KronosDataSourceWrapper? = null): R? {
        query.prepareFirstResult()
        val dataSource = wrapper.orDefault()
        return build(dataSource).firstOrNull(dataSource, mapper)
    }
}

/**
 * A select whose terminal operation constructs [R] from each active database row.
 *
 * For example, `User().select { UserDto(it.id, it.name) }.toList()` selects the two
 * arguments and invokes the constructor once per row. The planner still binds later
 * clauses against [T]. The DTO needs neither a zero-argument constructor nor a KPojo
 * factory, and its properties never take part in source-column lookup.
 */
class ConstructorSelectClause<T : KPojo, R : Any> @PublishedApi internal constructor(
    internal override val query: SelectClause<T, KPojo, T>,
    private val resultType: KType,
    mapper: (KronosRow) -> R
) : ConstructorQuery<R>(mapper) {
    init {
        // A live cursor supplies scalar arguments. A relation requires a separate
        // entity-loading stage and cannot occupy a single constructor position.
        require(query.context.cascadeFields.isEmpty()) { "Constructor arguments must be SQL expressions" }
        query.cascade(false)
    }

    override fun build(wrapper: KronosDataSourceWrapper?): KronosQueryTask =
        query.buildForResult(wrapper, resultType)

    fun where(selectCondition: ToFilter<T, Boolean?>? = null) = apply { query.where(selectCondition) }
    fun by(someFields: ToSelect<T, Any?>) = apply { query.by(someFields) }
    fun groupBy(someFields: ToSelect<T, Any?>) = apply { query.groupBy(someFields) }
    fun having(selectCondition: ToFilter<T, Boolean?>) = apply { query.having(selectCondition) }
    fun orderBy(someFields: ToSort<T, Any?>) = apply { query.orderBy(someFields) }
    fun orderByDesc(someFields: ToSort<T, Any?>) = apply { query.orderByDesc(someFields) }
    fun distinct() = apply { query.distinct() }
    fun take(count: Int) = apply { query.take(count) }
    fun skip(count: Int) = apply { query.skip(count) }

    /** Keep the DTO mapper on this receiver while the underlying query owns the bounds. */
    @PublishedApi
    internal fun bindLiteralLimit(page: SqlLimit, skipFirst: Boolean) =
        apply { query.bindLiteralLimit(page, skipFirst) }

    fun db(databaseName: String) = apply { query.db(databaseName) }
    fun patch(vararg pairs: Pair<String, Any?>) = apply { query.patch(*pairs) }
    fun lock(lock: SqlLock? = SqlLock.Update()) = apply { query.lock(lock) }
}

/**
 * Only the FIR-generated lambda reads one distinct position per constructor
 * argument and never exposes the row. Do not mark the query class itself or
 * arbitrary callbacks passed to its constructor by a wrapper.
 */
private class ConstructorArguments<R>(private val read: (KronosRow) -> R) : (KronosRow) -> R {
    override fun invoke(row: KronosRow): R = read(row)
}

/** Hide this inline implementation detail from Kotlin and Java source callers. */
@PublishedApi
@JvmSynthetic
internal fun <R> compilerConstructorMapper(mapper: (KronosRow) -> R): (KronosRow) -> R =
    ConstructorArguments(mapper)

/** A decorating wrapper creates a new function and therefore loses this guarantee. */
@InternalKronosApi
fun ((KronosRow) -> Any?).isCompiledConstructorMapper(): Boolean = this is ConstructorArguments<*>

/**
 * Compiler entry for `User().select { UserDto(it.id, it.name) }`. Split projection
 * capture from row mapping. The dynamic KPojo marker keeps implicit entity fields
 * out of metadata so only explicitly captured arguments describe the result.
 */
@PublishedApi
internal inline fun <reified T : KPojo, reified R : Any> T.selectConstructorProjection(
    noinline fields: ToSelect<T, Any?>,
    noinline mapper: (KronosRow) -> R
): ConstructorSelectClause<T, R> = ConstructorSelectClause(
    SelectClause<T, KPojo, T>(this, requireNotNull(fields), typeOf<KPojo>(), typeOf<KPojo?>()),
    typeOf<R>(),
    compilerConstructorMapper(mapper)
)

/** Only the closed type literals are shared. Capture fields and wrap the live mapper per call. */
@PublishedApi
internal fun <T : KPojo, R : Any> T.selectConstructorProjection(
    fields: ToSelect<T, Any?>,
    mapper: (KronosRow) -> R,
    markerType: KType,
    nullableMarkerType: KType,
    resultType: KType
): ConstructorSelectClause<T, R> = ConstructorSelectClause(
    SelectClause<T, KPojo, T>(this, requireNotNull(fields), markerType, nullableMarkerType),
    resultType,
    compilerConstructorMapper(mapper)
)

/** Preserve explicit database routing when an entity is paired with a database name. */
@PublishedApi
internal inline fun <reified T : KPojo, reified R : Any> Pair<T, String>.selectConstructorProjection(
    noinline fields: ToSelect<T, Any?>,
    noinline mapper: (KronosRow) -> R
): ConstructorSelectClause<T, R> = first.selectConstructorProjection<T, R>(fields, mapper).db(second)

/**
 * A derived select binds constructor arguments to the inner projection's visible
 * columns. Only the source needs a KPojo factory. The mapper creates the DTO.
 */
@PublishedApi
@Suppress("UNCHECKED_CAST")
internal inline fun <reified T : KPojo, reified R : Any> KSelectable<T>.selectConstructorProjection(
    noinline fields: ToSelect<T, Any?>,
    noinline mapper: (KronosRow) -> R
): ConstructorSelectClause<T, R> {
    // Use the same derived alias as ordinary nested selects.
    val source = Kronos.createKPojo(selectedType) as T
    val query = SelectClause<T, KPojo, T>(
        source, requireNotNull(fields), typeOf<KPojo>(), typeOf<KPojo?>(),
        sourceQuery = this, sourceAlias = DerivedQueryAlias
    )
    return ConstructorSelectClause(query, typeOf<R>(), compilerConstructorMapper(mapper))
}
