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

package com.kotlinorm.orm.union

import kotlin.jvm.JvmName

import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.InvalidDataAccessApiUsageException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.orm.select.replayLiteral
import com.kotlinorm.orm.select.skipping
import com.kotlinorm.orm.select.taking
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSetOperator
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.StaticTypeInfo
import kotlin.reflect.KType

class UnionClause<Selected : KPojo> internal constructor(
    selectables: List<KSelectable<out KPojo>>,
    selectedType: KType,
    nullableSelectedType: KType,
    initialUnionAll: Boolean = false
) : KSelectable<Selected>(selectables.first().pojo) {
    override val selectedType: KType = selectedType
    override val nullableSelectedType: KType = nullableSelectedType
    internal val selectables: MutableList<KSelectable<out KPojo>> = selectables.toMutableList()
    internal var unionAll: Boolean = initialUnionAll
    private var orderByItems: List<SqlOrderingItem> = emptyList()
    private var limitClause: SqlLimit? = null

    fun all(): UnionClause<Selected> {
        unionAll = true
        return this
    }

    /** Apply ordering to the union's output columns. */
    fun orderBy(vararg items: Pair<String, SqlOrdering>): UnionClause<Selected> {
        orderByItems = items.map { (columnName, ordering) ->
            SqlOrderingItem(
                expr = SqlExpr.Column(columnName = columnName),
                ordering = ordering
            )
        }
        return this
    }

    /** Bare UNION output labels sort in ascending order. Explicit pairs allow mixed directions. */
    fun orderBy(column: String, vararg others: String): UnionClause<Selected> =
        orderColumns(arrayOf(column, *others), SqlOrdering.Asc)

    /** Sort each named UNION output column in descending order. */
    fun orderByDesc(vararg columns: String): UnionClause<Selected> =
        orderColumns(columns, SqlOrdering.Desc)

    /** UNION refers to output labels, independent of either input table's aliases. */
    private fun orderColumns(columns: Array<out String>, direction: SqlOrdering): UnionClause<Selected> {
        orderByItems = columns.map { columnName ->
            SqlOrderingItem(SqlExpr.Column(columnName = columnName), direction)
        }
        return this
    }

    /** Keep an earlier, tighter bound, including zero, when fetching a first result. */
    fun take(count: Int): UnionClause<Selected> {
        limitClause = limitClause.taking(count)
        return this
    }

    /** Set the SQL offset independently so either order of skip and take keeps both clauses. */
    fun skip(count: Int): UnionClause<Selected> {
        limitClause = limitClause.skipping(count)
        return this
    }

    /** Reuse the literal SQL page only when no earlier call has changed this query's bounds. */
    @PublishedApi
    internal fun bindLiteralLimit(page: SqlLimit, skipFirst: Boolean) = apply {
        if (limitClause == null) limitClause = page
        else page.replayLiteral(skipFirst, { skip(it) }, { take(it) })
    }

    @PublishedApi
    internal override fun prepareFirstResult() {
        take(1)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapListInContext")
    fun toMapList(): List<Map<String, Any?>> = toMapList(wrapper)

    fun toMapList(wrapper: KronosDataSourceWrapper? = null): List<Map<String, Any?>> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toMapList(dataSource)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapInContext")
    fun toMap(): Map<String, Any?> = toMap(wrapper)

    fun toMap(wrapper: KronosDataSourceWrapper? = null): Map<String, Any?> {
        take(1)
        val dataSource = wrapper.orDefault()
        return build(dataSource).toMap(dataSource)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toMapOrNullInContext")
    fun toMapOrNull(): Map<String, Any?>? = toMapOrNull(wrapper)

    fun toMapOrNull(wrapper: KronosDataSourceWrapper? = null): Map<String, Any?>? {
        take(1)
        val dataSource = wrapper.orDefault()
        return build(dataSource).toMapOrNull(dataSource)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> toList(targetTypeInfo: StaticTypeInfo? = null): List<T> =
        toList<T>(wrapper, targetTypeInfo)

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @kotlin.internal.LowPriorityInOverloadResolution
    inline fun <reified T> toList(
        wrapper: KronosDataSourceWrapper? = null,
        targetTypeInfo: StaticTypeInfo? = null
    ): List<T> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList<T>(dataSource, targetTypeInfo)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toListInContext")
    fun toList(): List<Selected> = toList(wrapper)

    @JvmName("toProjectionList")
    @Suppress("UNCHECKED_CAST")
    fun toList(wrapper: KronosDataSourceWrapper? = null): List<Selected> {
        val dataSource = wrapper.orDefault()
        return build(dataSource).toList(dataSource, selectedType) as List<Selected>
    }

    internal override fun toSqlQueryPlan(wrapper: KronosDataSourceWrapper?): SqlQueryPlan {
        val dataSource = wrapper.orDefault()
        validateSqlServerLimit(dataSource)
        val parameters = linkedMapOf<String, Any?>()
        val parameterFields = linkedMapOf<String, Field>()
        val parameterCounter = mutableMapOf<String, Int>()
        val compiledSqlSlots = SqlSlotBindings()
        val queries = selectables.map { selectable ->
            selectable.materializeSqlQuery(
                parameters, parameterCounter, dataSource, parameterFields, compiledSqlSlots
            )
        }
        val query = queries.reduce { left, right ->
            SqlQuery.Set(
                left = left,
                operator = SqlSetOperator.Union(if (unionAll) SqlQuantifier.All else null),
                right = right
            )
        }.withUnionTail()
        return SqlQueryPlan(query, parameters, parameterFields, compiledSqlSlots.takeUnless { it.isEmpty })
    }

    private fun validateSqlServerLimit(dataSource: KronosDataSourceWrapper) {
        if (dataSource === NoneDataSourceWrapper) return
        if (dataSource.dbType == DBType.Mssql && limitClause != null && orderByItems.isEmpty()) {
            throw InvalidDataAccessApiUsageException(
                "SQL Server union take() requires orderBy() because OFFSET/FETCH cannot be rendered without ORDER BY."
            )
        }
    }

    private fun SqlQuery.withUnionTail(): SqlQuery =
        if (this is SqlQuery.Set) {
            copy(orderBy = orderByItems, limit = limitClause)
        } else {
            this
        }

    override fun build(wrapper: KronosDataSourceWrapper?): KronosQueryTask {
        val dataSource = wrapper.orDefault()
        val plan = toSqlQueryPlan(dataSource)
        val renderedSql = renderStatement(
            dataSource, plan.query, plan.parameters, plan.parameterFields, plan.compiledSqlSlots
        )
        return KronosQueryTask(
            KronosAtomicQueryTask(
                sql = renderedSql.sql,
                paramMap = renderedSql.parameters,
                operationType = KOperationType.SELECT,
                statement = plan.query,
                targetType = selectedType,
                resultColumns = resultColumns(),
                listParameterOccurrences = renderedSql.listParameterOccurrences
            )
        )
    }
}
