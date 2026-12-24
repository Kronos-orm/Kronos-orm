/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.delete.DeleteClause
import com.kotlinorm.orm.pagination.Cursor
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.orm.update.UpdateClause
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.jvm.JvmName
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Entity.where { ... } represents a full-row SELECT. A subsequent select reads
 * that query as a derived table, exactly like select().where { ... }.select { ... }.
 * Keep the query lazy so conditional writes do not allocate a read plan.
 */
open class FilteredQuery<T : KPojo> @PublishedApi internal constructor(
    protected val source: T,
    final override val selectedType: KType,
    final override val nullableSelectedType: KType,
    predicate: ToFilter<T, Boolean?>?
) : KSelectable<T>(source) {
    private val query by lazy { source.selectWithType(selectedType, nullableSelectedType).where(predicate) }

    override fun build(wrapper: KronosDataSourceWrapper?): KronosQueryTask = query.build(wrapper)

    @PublishedApi
    internal override fun toSqlQueryPlan(wrapper: KronosDataSourceWrapper?): SqlQueryPlan = query.toSqlQueryPlan(wrapper)

    @PublishedApi
    internal override fun outputStableKeyCandidates() = query.outputStableKeyCandidates()

    internal override fun buildTotalCountTask(wrapper: KronosDataSourceWrapper?) = query.buildTotalCountTask(wrapper)

    internal override fun prepareFirstResult() = query.prepareFirstResult()

    // Read modifiers leave the mutation-capable stage.
    fun single() = query.single()
    fun take(count: Int) = query.take(count)
    fun skip(count: Int) = query.skip(count)
    fun db(databaseName: String) = query.db(databaseName)
    fun orderBy(someFields: ToSort<T, Any?>) = query.orderBy(someFields)
    fun orderByDesc(someFields: ToSort<T, Any?>) = query.orderByDesc(someFields)

    fun groupBy(someFields: ToSelect<T, Any?>) = query.groupBy(someFields)
    fun distinct() = query.distinct()
    fun cascade(enabled: Boolean) = query.cascade(enabled)
    fun cascade(someFields: ToReference<T, Any?>) = query.cascade(someFields)
    fun by(someFields: ToSelect<T, Any?>) = query.by(someFields)
    fun where(selectCondition: ToFilter<T, Boolean?>? = null) = query.where(selectCondition)
    fun having(selectCondition: ToFilter<T, Boolean?>? = null) = query.having(selectCondition)
    fun page(pageIndex: Int, pageSize: Int) = query.page(pageIndex, pageSize)
    fun cursor(pageSize: Int, after: Cursor? = null) = query.cursor(pageSize, after)
    fun patch(vararg pairs: Pair<String, Any?>) = query.patch(*pairs)
    fun lock(lock: SqlLock? = SqlLock.Update()) = query.lock(lock)

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun toList(): List<T> = toList(wrapper)

    fun toList(wrapper: KronosDataSourceWrapper? = null): List<T> = query.toList(wrapper)

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified R> toList(targetTypeInfo: StaticTypeInfo? = null): List<R> =
        toList<R>(wrapper, targetTypeInfo)

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified R> toList(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<R> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList<R>(dataSource, targetTypeInfo)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapListInContext")
    fun toMapList() = toMapList(wrapper)

    fun toMapList(wrapper: KronosDataSourceWrapper? = null) = query.toMapList(wrapper)

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapInContext")
    fun toMap() = toMap(wrapper)

    fun toMap(wrapper: KronosDataSourceWrapper? = null) = query.toMap(wrapper)

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapOrNullInContext")
    fun toMapOrNull() = toMapOrNull(wrapper)

    fun toMapOrNull(wrapper: KronosDataSourceWrapper? = null) = query.toMapOrNull(wrapper)
}

/** Only an explicit predicate can enter a write operation. */
class FilteredRows<T : KPojo> @PublishedApi internal constructor(
    source: T,
    selectedType: KType,
    nullableSelectedType: KType,
    private val predicate: ToFilter<T, Boolean?>
) : FilteredQuery<T>(source, selectedType, nullableSelectedType, predicate) {
    /** Reject an omitted predicate or empty SET before either can widen the update. */
    fun update(assignments: KTableForSet<T>.(T) -> Unit): UpdateClause<T> {
        val clause = UpdateClause.forExplicitSet(source, selectedType).where(predicate)
        requireNotNull(clause.context.where) { "UPDATE requires a WHERE predicate" }
        clause.set(assignments)
        // An empty SET otherwise means "write all entity columns" to UpdatePlanner.
        require(clause.context.setPairs.isNotEmpty()) { "UPDATE requires at least one assignment" }
        return clause
    }

    /** Check the user's condition before the planner adds any soft-delete guard. */
    fun delete(): DeleteClause<T> {
        val clause = DeleteClause(source, selectedType).where(predicate)
        requireNotNull(clause.context.where) { "DELETE requires a WHERE predicate" }
        return clause
    }
}

/** Only a direct entity with an explicit predicate can enter the writable stage. */
inline fun <reified T : KPojo> T.where(noinline predicate: ToFilter<T, Boolean?>): FilteredRows<T> =
    FilteredRows(this, typeOf<T>(), typeOf<T?>(), predicate)
