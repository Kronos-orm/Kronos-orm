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

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForInsertSelect.Companion.afterInsertSelect
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.generator.resolveGeneratedPrimaryKeyValue
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.beans.task.executeSingleInsert
import com.kotlinorm.beans.task.jdbcNullParameterTypeHints
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeInsertClause
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.orm.union.UnionClause
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.types.ToInsertSelect
import com.kotlinorm.types.ToReference
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.createKPojo
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.allocateBindParameterName
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.resolvePrimaryKey
import kotlin.jvm.JvmName

class InsertClause<T : KPojo>(val pojo: T) {
    private val metadata = pojo.resolveRuntimeMetadata()
    private val paramMap = pojo.toDataMap()
    private val tableName = metadata.tableName
    private val primaryKey = metadata.primaryKey ?: resolvePrimaryKey(metadata.kType, metadata.allColumns)
    internal var allColumns = metadata.allColumns
    private var cascadeEnabled = true
    private var withGeneratedId = false
    private var identityGeneratedKeyField: Field? = null
    private var sourceQuery: KSelectable<*>? = null
    private var sourceUnion: UnionClause<*>? = null
    private var sourceValueProvider: ((List<Field>) -> List<List<Any?>>)? = null

    /**
     * cascadeAllowed
     *
     * Fields that are allowed to use cascade, if not set, all fields are allowed to use cascade
     *
     * 允许级联的字段，若为空则允许所有字段级联
     */
    internal var cascadeAllowed: Set<Field>? = null

    fun cascade(enabled: Boolean): InsertClause<T> {
        cascadeEnabled = enabled
        return this
    }

    fun cascade(someFields: ToReference<T, Any?>): InsertClause<T> {
        someFields ?: throw EmptyFieldsException()
        cascadeEnabled = true
        pojo.afterReference {
            someFields(it)
            if (fields.isEmpty()) throw EmptyFieldsException()
            cascadeAllowed = fields.toSet()
        }
        return this
    }

    fun withId(): InsertClause<T> {
        withGeneratedId = true
        return this
    }

    internal fun withPreparedPrimaryKey(fieldName: String, value: Any?): InsertClause<T> = apply {
        paramMap[fieldName] = value
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosActionTask = build(wrapper)

    /** A caller may add hooks or merge the returned action, even for a single row. */
    fun build(wrapper: KronosDataSourceWrapper? = null): KronosActionTask =
        withInsertTask(wrapper, single = { it.toKronosActionTask() }, action = { it })

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    /** Immediate execution can avoid a mutable action list only when no cascade hooks are needed. */
    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult =
        withInsertTask(wrapper, single = { it.executeSingleInsert(wrapper) }, action = { it.execute(wrapper) })

    /**
     * Plan previews and immediate execution identically. Defaults and key generation
     * determine the actual VALUES shape before binding. A source query or a possible
     * relationship needs the complete action planner and its completion hooks.
     */
    private inline fun <R> withInsertTask(
        wrapper: KronosDataSourceWrapper?,
        single: (KronosAtomicActionTask) -> R,
        action: (KronosActionTask) -> R
    ): R {
        val dataSource = wrapper.orDefault()
        if (sourceQuery != null || sourceUnion != null) return action(buildSourceInsert(dataSource))

        val fields = prepareInsertFields(includeUnsetDefaultValueFields = false)
        val task = insertTemplate(dataSource, tableName, fields).bind(
            dataSource, paramMap, metadata.fieldMap, fields, identityGeneratedKeyField.takeIf { withGeneratedId }
        )
        // Only non-column fields can reference related entities. Dynamic mappings may change
        // between clause creation and execution, so let the cascade planner inspect them again.
        val checkReferences = cascadeEnabled && (metadata.dynamic || metadata.allFields.any { !it.isColumn })
        if (!checkReferences) return single(task)
        return action(CascadeInsertClause.build(true, cascadeAllowed, pojo, task))
    }

    /**
     * A source projection may introduce new placeholders and fields. Resolve those together
     * with the target mapping, preserving parameter expansion and generated-key metadata.
     */
    private fun buildSourceInsert(dataSource: KronosDataSourceWrapper): KronosActionTask {
        val toInsertFields = prepareInsertFields(includeUnsetDefaultValueFields = sourceValueProvider != null)
        val parameterValues = linkedMapOf<String, Any?>()
        val parameterFields = linkedMapOf<String, Field>()
        val statement = buildSourceInsertStatement(dataSource, toInsertFields, parameterValues, parameterFields)
        val renderedSql = renderStatement(
            dataSource,
            statement,
            parameterValues,
            metadata.fieldMap + parameterFields
        )
        val jdbcTypeHints = toInsertFields.jdbcNullParameterTypeHints(renderedSql.parameters)
        return CascadeInsertClause.build(
            cascadeEnabled,
            cascadeAllowed,
            pojo,
            KronosAtomicActionTask(
                renderedSql.sql,
                renderedSql.parameters,
                operationType = KOperationType.INSERT,
                statement = statement,
                stash = JdbcParameterTypeHints.stashFor(jdbcTypeHints),
                generatedKeyField = identityGeneratedKeyField.takeIf { withGeneratedId },
                listParameterOccurrences = renderedSql.listParameterOccurrences
            )
        )
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("toSqlStatementInContext")
    fun toSqlStatement(
        parameterValues: MutableMap<String, Any?> = linkedMapOf()
    ): SqlDmlStatement.Insert = toSqlStatement(parameterValues, wrapper)

    /**
     * Expose the same insertable columns as build while collecting raw values for the caller.
     * Keep INSERT SELECT parameter allocation with the projection so names remain collision-free.
     */
    fun toSqlStatement(
        parameterValues: MutableMap<String, Any?> = linkedMapOf(),
        wrapper: KronosDataSourceWrapper? = null
    ): SqlDmlStatement.Insert {
        val dataSource = wrapper.orDefault()
        val toInsertFields = prepareInsertFields(includeUnsetDefaultValueFields = sourceValueProvider != null)
        if (sourceQuery != null || sourceUnion != null) {
            return buildSourceInsertStatement(dataSource, toInsertFields, parameterValues, linkedMapOf())
        }
        toInsertFields.forEach { field ->
            parameterValues[field.name] = paramMap[field.name]
        }
        return singleRowStatement(tableName, toInsertFields.map { it.columnName }, toInsertFields.map { it.name })
    }

    /**
     * Materialize the query once and preserve source parameters before binding the mapping.
     * One projection replaces the existing selection. Multiple projections retain the complete
     * original query as their source, including any grouping, ordering and pagination.
     */
    private fun buildSourceInsertStatement(
        dataSource: KronosDataSourceWrapper,
        toInsertFields: List<Field>,
        parameterValues: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>
    ): SqlDmlStatement.Insert {
        val sourceSelectable = sourceQuery ?: sourceUnion ?: error("INSERT SELECT requires a source query.")
        val source = sourceSelectable.materializeSqlQuery(
            parameterValues,
            mutableMapOf(),
            dataSource,
            parameterFields
        )
        // Validate every row before allocating any mapping parameters. Identity and
        // default policies make the final target width a runtime property.
        val rows = sourceValueProvider?.invoke(toInsertFields)
        val finalSource = if (rows == null) {
            source.also { it.validateInsertSelectArity(toInsertFields.size) }
        } else {
            rows.forEach { row ->
                require(row.isNotEmpty() && row.size == toInsertFields.size) {
                    "Insert-select value count (${row.size}) must match target insertable field count (${toInsertFields.size})."
                }
            }
            // A single shared map allocates collision-free bind names in row-major order.
            val projections = rows.map { row ->
                row.mapIndexed { index, value ->
                    value.toInsertSelectSqlExpr(toInsertFields[index], parameterValues, parameterFields, dataSource)
                }
            }
            if (projections.size == 1) source.rewriteProjection(projections.single())
            else source.expandInsertRows(projections, toInsertFields, dataSource.dbType)
        }
        return SqlDmlStatement.Insert(
            table = SqlTable.Ident(tableName),
            columns = toInsertFields.map { SqlIdentifier.of(it.columnName) },
            mode = SqlInsertMode.Subquery(finalSource)
        )
    }

    @PublishedApi
    internal fun <S : KPojo> fromSource(
        query: KSelectable<S>,
        values: ToInsertSelect<S, Any?> = null
    ): InsertClause<T> {
        if (query is UnionClause<*>) {
            sourceQuery = null
            sourceUnion = query
        } else {
            sourceQuery = query
            sourceUnion = null
        }
        sourceValueProvider = values?.let { insertValues ->
            {
                @Suppress("UNCHECKED_CAST")
                val source = createKPojo(query.selectedType) as S
                source.afterInsertSelect { insertValues(it) }
            }
        }
        cascadeEnabled = false
        return this
    }

    @PublishedApi
    internal fun fromSource(
        query: UnionClause<*>,
        values: ((List<Field>) -> List<Any?>)? = null
    ): InsertClause<T> {
        sourceQuery = null
        sourceUnion = query
        sourceValueProvider = values?.let { project -> { fields -> listOf(project(fields)) } }
        cascadeEnabled = false
        return this
    }

    /**
     * Generate application keys once, writing them back to both the snapshot and entity.
     * Existing and explicitly prepared keys must not request a generated key from the driver.
     */
    private fun preparePrimaryKey() {
        val name = primaryKey.name
        val supplied = paramMap[name] != null
        // An explicit database default also owns key generation, independently of withId().
        identityGeneratedKeyField = primaryKey.takeIf {
            !supplied && it.primaryKey == PrimaryKeyType.IDENTITY && it.defaultValue == null
        }
        if (supplied || primaryKey.primaryKey == PrimaryKeyType.IDENTITY) return
        primaryKey.resolveGeneratedPrimaryKeyValue(null)?.let { generated ->
            paramMap[name] = generated
            pojo[name] = generated
        }
    }

    /**
     * Run enabled strategies in assignment order before deciding which columns use defaults.
     * An INSERT SELECT mapping can explicitly fill defaulted columns, while absent identity
     * values are always delegated to the database.
     */
    private fun prepareInsertFields(includeUnsetDefaultValueFields: Boolean): List<Field> {
        preparePrimaryKey()
        metadata.createTimeStrategy?.execute(timeStrategy = true) { field, value -> paramMap[field.name] = value }
        metadata.updateTimeStrategy?.execute(timeStrategy = true) { field, value -> paramMap[field.name] = value }
        metadata.optimisticLockStrategy?.execute { field, value -> paramMap[field.name] = value }
        metadata.logicDeleteStrategy?.execute(defaultValue = false) { field, value -> paramMap[field.name] = value }

        // A fully populated row can use the metadata list directly. Copy only when an
        // omitted field actually changes the SQL layout, keeping the original column order.
        val columns = allColumns
        val omitted = columns.indexOfFirst { it.omitFromInsert(includeUnsetDefaultValueFields) }
        // A source projection is user code. Keep its list private even when all fields qualify.
        if (omitted < 0) return if (sourceValueProvider == null) columns else columns.toMutableList()
        val fields = ArrayList<Field>(columns.size - 1)
        for (index in 0 until omitted) fields.add(columns[index])
        for (index in omitted + 1 until columns.size) {
            val field = columns[index]
            if (!field.omitFromInsert(includeUnsetDefaultValueFields)) fields.add(field)
        }
        return fields
    }

    /** Read the row only for columns whose omission depends on whether a value was supplied. */
    private fun Field.omitFromInsert(includeUnsetDefaultValueFields: Boolean): Boolean {
        val optional = primaryKey == PrimaryKeyType.IDENTITY || (!includeUnsetDefaultValueFields && defaultValue != null)
        return !isColumn || (optional && paramMap[name] == null)
    }

    private fun SqlQuery.rewriteProjection(values: List<SqlExpr>): SqlQuery =
        when (this) {
            is SqlQuery.Select -> copy(select = values.map { SqlSelectItem.Expr(it.remapSelectOutputReferences(select)) })
            is SqlQuery.Set -> copy(left = left.rewriteProjection(values), right = right.rewriteProjection(values))
            is SqlQuery.With -> copy(query = query.rewriteProjection(values))
            is SqlQuery.Values -> error("INSERT SELECT source projection rewrite requires a SELECT query.")
        }

    private fun SqlQuery.validateInsertSelectArity(expected: Int) {
        when (this) {
            is SqlQuery.Select -> requireInsertSelectArity(select.size, expected)
            is SqlQuery.Set -> {
                left.validateInsertSelectArity(expected)
                right.validateInsertSelectArity(expected)
            }
            is SqlQuery.With -> query.validateInsertSelectArity(expected)
            is SqlQuery.Values -> values.forEach { row -> requireInsertSelectArity(row.size, expected) }
        }
    }

    private fun requireInsertSelectArity(actual: Int, expected: Int) {
        require(actual == expected) {
            "Insert-select source column count ($actual) must match target insertable field count ($expected)."
        }
    }

    private fun SqlExpr.remapSelectOutputReferences(selectItems: List<SqlSelectItem>): SqlExpr {
        val outputExprs = selectItems.mapNotNull { item ->
            val exprItem = item as? SqlSelectItem.Expr ?: return@mapNotNull null
            val metadata = exprItem.metadata ?: return@mapNotNull null
            val source = metadata.source
            metadata.outputName to when {
                metadata.scope == SqlSelectItemSourceScope.Source && source != null -> SqlExpr.Column(
                    tableName = source.tableName,
                    columnName = source.columnName,
                    qualifier = source.qualifier,
                    identifier = source.identifier
                )
                else -> metadata.expression
            }
        }.toMap()

        if (outputExprs.isEmpty()) return this

        return object : SqlNodeRewriter {
            override fun rewriteExpr(expr: SqlExpr): SqlExpr =
                when (expr) {
                    is SqlExpr.Column -> outputExprs[expr.columnName] ?: outputExprs[expr.identifier.last] ?: expr
                    else -> super.rewriteExpr(expr)
                }
        }.rewriteExpr(this)
    }

    private fun Any?.toInsertSelectSqlExpr(
        targetField: Field,
        parameterValues: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>,
        dataSource: KronosDataSourceWrapper
    ): SqlExpr {
        return when (this) {
            null -> SqlExpr.NullLiteral
            is SqlExpr -> this
            is KronosFunctionExpr -> expr
            is Field -> SqlExpr.Column(
                tableName = tableName.takeIf { it.isNotBlank() },
                columnName = columnName
            )
            is KSelectable<*> -> SqlExpr.Subquery(
                materializeSqlQuery(parameterValues, mutableMapOf(), dataSource, parameterFields)
            )
            else -> {
                val paramName = allocateBindParameterName(
                    targetField.name,
                    parameterValues,
                    mutableMapOf()
                )
                parameterValues[paramName] = this
                parameterFields[paramName] = targetField
                SqlExpr.Parameter(SqlParameter.Named(paramName))
            }
        }
    }

}
