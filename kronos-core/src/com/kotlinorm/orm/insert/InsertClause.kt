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
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.functions.InsertSlot
import com.kotlinorm.orm.sql.importQuery
import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.syntax.inspect.SqlParameterCollector
import com.kotlinorm.beans.dsl.KTableForInsertSelect.Companion.afterInsertSelect
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.generator.resolveGeneratedPrimaryKeyValue
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.beans.task.executeSingleAction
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
        withInsertTask(wrapper.orDefault(), single = { it.toKronosActionTask() }, action = { it })

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    /** Immediate execution can avoid a mutable action list only when no cascade hooks are needed. */
    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult {
        // A dynamic provider may switch tenants. Bind and execute against the same connection provider.
        val dataSource = wrapper.orDefault()
        return withInsertTask(dataSource, single = { it.executeSingleAction(dataSource) }, action = { it.execute(dataSource) })
    }

    /**
     * Plan previews and immediate execution identically. Defaults and key generation
     * determine the actual VALUES shape before binding. A source query or a possible
     * relationship needs the complete action planner and its completion hooks.
     */
    private inline fun <R> withInsertTask(
        dataSource: KronosDataSourceWrapper,
        single: (KronosAtomicActionTask) -> R,
        action: (KronosActionTask) -> R
    ): R {
        if (sourceQuery != null || sourceUnion != null) return action(buildSourceInsert(dataSource))

        prepareInsertValues()
        val task = bindInsertRow(
            dataSource, tableName, allColumns, paramMap, metadata.fieldMap,
            identityGeneratedKeyField.takeIf { withGeneratedId }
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
        val slotBindings = SqlSlotBindings()
        val statement = buildSourceInsertStatement(
            dataSource, toInsertFields, parameterValues, parameterFields, slotBindings
        )
        val renderedSql = renderStatement(
            dataSource,
            statement,
            parameterValues,
            metadata.fieldMap + parameterFields,
            slotBindings.takeUnless { it.isEmpty }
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
        parameterValues: MutableMap<String, Any?> = linkedMapOf(),
        slotBindings: SqlSlotBindings? = null
    ): SqlDmlStatement.Insert = toSqlStatement(parameterValues, wrapper, slotBindings)

    /**
     * Expose the same insertable columns as build while collecting raw values for the caller.
     * Keep INSERT SELECT parameter allocation with the projection so names remain collision-free.
     */
    fun toSqlStatement(
        parameterValues: MutableMap<String, Any?> = linkedMapOf(),
        wrapper: KronosDataSourceWrapper? = null,
        slotBindings: SqlSlotBindings? = null
    ): SqlDmlStatement.Insert {
        val dataSource = wrapper.orDefault()
        val toInsertFields = prepareInsertFields(includeUnsetDefaultValueFields = sourceValueProvider != null)
        if (sourceQuery != null || sourceUnion != null) {
            return buildSourceInsertStatement(
                dataSource, toInsertFields, parameterValues, linkedMapOf(), slotBindings
            )
        }
        val template = insertTemplate(dataSource, tableName, toInsertFields)
        if (slotBindings != null) return template.bindSlots(toInsertFields, paramMap, slotBindings)
        for (field in toInsertFields) parameterValues[field.name] = paramMap[field.name]
        return template.statement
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
        parameterFields: MutableMap<String, Field>,
        slotBindings: SqlSlotBindings? = null
    ): SqlDmlStatement.Insert {
        val sourceSelectable = sourceQuery ?: sourceUnion ?: error("INSERT SELECT requires a source query.")
        // Keep query slots separate until the final projection shape is known. A mapped
        // row is emitted before the source subquery in SQL, and multi-row expansion repeats
        // the source AST once per branch. Materialization order alone cannot describe either.
        val sourceSlotBindings = SqlSlotBindings()
        val source = sourceSelectable.materializeSqlQuery(
            parameterValues,
            mutableMapOf(),
            dataSource,
            parameterFields,
            sourceSlotBindings
        )
        // Validate every row before allocating any mapping parameters. Identity and
        // default policies make the final target width a runtime property.
        val rows = sourceValueProvider?.invoke(toInsertFields)
        val finalSlotBindings = SqlSlotBindings()
        val finalSource = if (rows == null) {
            source.validateInsertSelectArity(toInsertFields.size)
            finalSlotBindings.importQuery(source, sourceSlotBindings)
        } else {
            rows.forEach { row ->
                require(row.isNotEmpty() && row.size == toInsertFields.size) {
                    "Insert-select value count (${row.size}) must match target insertable field count (${toInsertFields.size})."
                }
            }
            // Materialize each cell once. A UNION may copy it into several branches, so
            // import its scope only when attaching the expression to the final query.
            val projections = rows.map { row ->
                row.mapIndexed { index, cell ->
                    val value = if (cell is InsertSlot && slotBindings == null) cell.value else cell
                    value.toInsertCell(toInsertFields[index], parameterValues, parameterFields, dataSource)
                }
            }
            if (projections.size == 1 && (sourceSlotBindings.isEmpty || !source.hasProjectedSlots())) {
                val scoped = finalSlotBindings.importQuery(source, sourceSlotBindings)
                scoped.rewriteProjection(projections.single(), finalSlotBindings)
            } else {
                // A source projection containing a parameter may be dropped or referenced
                // twice. Keep it inside the derived table, including its original bindings.
                val expressions = projections.map { row -> row.map { it.attach(finalSlotBindings) } }
                source.expandInsertRows(expressions, toInsertFields, dataSource.dbType) {
                    finalSlotBindings.importQuery(source, sourceSlotBindings)
                }
            }
        }
        val bound = if (finalSlotBindings.isEmpty) finalSource else {
            checkNotNull(slotBindings) { "An INSERT SELECT with compiled SQL slots requires a slot-binding output scope." }
                .importQuery(finalSource, finalSlotBindings)
        }
        return SqlDmlStatement.Insert(
            table = SqlTable.Ident(tableName),
            columns = toInsertFields.map { SqlIdentifier.of(it.columnName) },
            mode = SqlInsertMode.Subquery(bound)
        )
    }

    /** Repeated projections share SQL structure but never another branch's slot ids. */
    private class InsertCell(private val expression: SqlExpr, private val bindings: SqlSlotBindings? = null) {
        fun attach(destination: SqlSlotBindings) = destination.importExpression(expression, bindings)
    }

    /** Only rewritten SELECT lists need protection. WHERE and JOIN survive in place. */
    private fun SqlQuery.hasProjectedSlots(): Boolean = when (this) {
        is SqlQuery.Select -> select.any { item ->
            item is SqlSelectItem.Expr && SqlParameterCollector.collectParameters(item.expr).any { it is SqlParameter.SlotRef }
        }
        is SqlQuery.Set -> left.hasProjectedSlots() || right.hasProjectedSlots()
        is SqlQuery.With -> query.hasProjectedSlots()
        is SqlQuery.Values -> true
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
    private fun prepareInsertValues() {
        preparePrimaryKey()
        metadata.createTimeStrategy?.execute(timeStrategy = true) { field, value -> paramMap[field.name] = value }
        metadata.updateTimeStrategy?.execute(timeStrategy = true) { field, value -> paramMap[field.name] = value }
        metadata.optimisticLockStrategy?.execute { field, value -> paramMap[field.name] = value }
        metadata.logicDeleteStrategy?.execute(defaultValue = false) { field, value -> paramMap[field.name] = value }
    }

    /** A source callback may inspect or modify its column list, so give it an isolated copy. */
    private fun prepareInsertFields(includeUnsetDefaultValueFields: Boolean): List<Field> {
        prepareInsertValues()
        val fields = allColumns.insertableFields(paramMap, includeUnsetDefaultValueFields)
        return if (sourceValueProvider != null && fields === allColumns) fields.toMutableList() else fields
    }

    private fun SqlQuery.rewriteProjection(values: List<InsertCell>, slots: SqlSlotBindings): SqlQuery =
        when (this) {
            is SqlQuery.Select -> {
                val rewriter = outputReferences(select)
                copy(select = values.map { cell ->
                    val expression = cell.attach(slots)
                    SqlSelectItem.Expr(rewriter?.rewriteExpr(expression) ?: expression)
                })
            }
            is SqlQuery.Set -> copy(left = left.rewriteProjection(values, slots), right = right.rewriteProjection(values, slots))
            is SqlQuery.With -> copy(query = query.rewriteProjection(values, slots))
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

    /**
     * Build one label lookup per source SELECT. Reuse it across all target expressions,
     * even when several cells refer to the same computed output of a derived source.
     */
    private fun outputReferences(selectItems: List<SqlSelectItem>): SqlNodeRewriter? {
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

        if (outputExprs.isEmpty()) return null

        return object : SqlNodeRewriter {
            // A scalar subquery owns its own column namespace.
            override fun rewriteQuery(query: SqlQuery): SqlQuery = query

            override fun rewriteExpr(expr: SqlExpr): SqlExpr =
                when (expr) {
                    is SqlExpr.Column -> outputExprs[expr.columnName] ?: outputExprs[expr.identifier.last] ?: expr
                    else -> super.rewriteExpr(expr)
                }
        }
    }

    /**
     * Preserve SQL expressions and bind captured values against the final target field.
     * A scalar subquery supplies its own scope. A named value only needs a unique key
     * because the same property may already be present in the source predicates.
     */
    private fun Any?.toInsertCell(
        targetField: Field,
        parameterValues: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>,
        dataSource: KronosDataSourceWrapper
    ): InsertCell {
        return when (this) {
            null -> InsertCell(SqlExpr.NullLiteral)
            is InsertSlot -> {
                val bindings = SqlSlotBindings()
                val slot = parameter.parameter as SqlParameter.SlotRef
                bindings.bind(slot, SqlSlotBinding(value, targetField, sourceType))
                InsertCell(parameter, bindings)
            }
            is SqlExpr -> InsertCell(this)
            is KronosFunctionExpr -> InsertCell(expr)
            is Field -> InsertCell(SqlExpr.Column(
                tableName = tableName.takeIf { it.isNotBlank() },
                columnName = columnName
            ))
            is KSelectable<*> -> {
                // Evaluate once, even if UNION needs to attach this cell more than once.
                val bindings = SqlSlotBindings()
                val query = materializeSqlQuery(parameterValues, mutableMapOf(), dataSource, parameterFields, bindings)
                InsertCell(SqlExpr.Subquery(query), bindings)
            }
            else -> {
                val paramName = allocateBindParameterName(
                    targetField.name,
                    parameterValues,
                    mutableMapOf()
                )
                parameterValues[paramName] = this
                parameterFields[paramName] = targetField
                InsertCell(SqlExpr.Parameter(SqlParameter.Named(paramName)))
            }
        }
    }

}
