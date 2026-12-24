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

package com.kotlinorm.orm.upsert

import com.kotlinorm.Kronos.primaryKeyStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.dsl.rawSqlSelectItem
import com.kotlinorm.beans.generator.resolveGeneratedPrimaryKeyValue
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.beans.task.jdbcNullParameterTypeHints
import com.kotlinorm.beans.task.jdbcNullType
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.select.selectWithType
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.orm.statement.mutationKey
import com.kotlinorm.orm.statement.ParameterSource
import com.kotlinorm.orm.update.updateWithType
import com.kotlinorm.orm.statement.mutationTable
import com.kotlinorm.orm.statement.MutationSubqueries
import com.kotlinorm.orm.statement.mutationTarget
import com.kotlinorm.orm.statement.mutationParameter
import com.kotlinorm.orm.statement.namedAssignment
import com.kotlinorm.orm.statement.slotAssignment
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlConflictTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.syntax.statement.SqlUpsertAction
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSet
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.LinkedHashSet
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.codec.PreparedValue
import com.kotlinorm.utils.codec.PreparedValueKind
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.toLinkedSet
import kotlin.jvm.JvmName
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Update Clause
 *
 * Creates an update clause for the given pojo.
 *
 * @param T the type of the pojo
 *
 * @property pojo the pojo for the update
 * @param setUpsertFields the fields to update
 * @author Jieyao Lu, OUSC
 */
class UpsertClause<T : KPojo>(
    private val pojo: T,
    private val targetType: KType,
    private var setUpsertFields: ToSelect<T, Any?> = null
) {
    private val metadata = pojo.resolveRuntimeMetadata()
    private var paramMap = pojo.toDataMap()
    private var tableName = metadata.tableName
    private var createTimeStrategy = metadata.createTimeStrategy
    private var updateTimeStrategy = metadata.updateTimeStrategy
    private var logicDeleteStrategy = metadata.logicDeleteStrategy
    private var optimisticStrategy = metadata.optimisticLockStrategy
    internal var allFields = metadata.allFields
    private var onConflict = false
    private val requestedUpdates: LinkedHashSet<Field> = []
    private var onFields: LinkedHashSet<Field> = []
    private var cascadeEnabled = true
    private var cascadeAllowed: Set<Field>? = null
    private var lock: SqlLock? = null
    private var paramMapNew = mutableMapOf<Field, Any?>()
    private var conflictAssignmentValues = mutableMapOf<Field, Any?>()
    private var generatedPrimaryKey: Pair<Field, Any?>? = null

    init {
        if (setUpsertFields != null) {
            pojo.afterSelect {
                setUpsertFields!!(it)
                if (fields.isEmpty()) {
                    throw EmptyFieldsException()
                }
                requestedUpdates += fields
            }
        }
    }

    /**
     * Set the fields on which the update clause will be applied.
     *
     * @param someFields on which the update clause will be applied
     * @throws EmptyFieldsException if the new value is null
     * @return the upsert UpdateClause object
     */
    fun on(someFields: ToSelect<T, Any?>): UpsertClause<T> {
        if (null == someFields) throw EmptyFieldsException()
        pojo.afterSelect {
            someFields(it)
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }
            onFields += fields.toSet()
        }
        return this
    }

    /**
     * On duplicate key update
     *
     * **Please define constraints before using onConflict**
     *
     * @return the upsert UpdateClause object
     */
    fun onConflict(): UpsertClause<T> {
        onConflict = true
        return this
    }

    fun onConflict(fields: KTableForSelect<T>.(T) -> Any?): UpsertClause<T> = on(fields).onConflict()

    /** Conflict assignments are SQL expressions. Never replace values bound to the INSERT row. */
    fun update(assignments: KTableForSet<T>.(current: T, incoming: T) -> Unit): UpsertClause<T> {
        require(onConflict) { "Call onConflict before defining conflict assignments" }
        val scope = KTableForSet<T>()
        scope.assignments(pojo, pojo)
        require(scope.fields.isNotEmpty()) { "Expected at least one conflict assignment" }
        scope.fields.forEach { field ->
            val value = scope.fieldParamMap[field]
            // A captured scalar is a separate parameter, even when its column is also
            // present in the INSERT row. Never overwrite the incoming value.
            val compiled = scope.compiledAssignment(field)
            conflictAssignmentValues[field] = compiled?.takeIf { it.binding.value === value } ?: when (value) {
                is SqlExpr, is KronosFunctionExpr, is KSelectable<*> -> value
                else -> KronosFunctionExpressions.conditional("VALUE", listOf(value))
            }
            requestedUpdates += field
        }
        return this
    }

    fun cascade(enabled: Boolean): UpsertClause<T> {
        this.cascadeEnabled = enabled
        return this
    }

    fun cascade(someFields: ToReference<T, Any?>): UpsertClause<T> {
        if (someFields == null) throw EmptyFieldsException()
        cascadeEnabled = true
        pojo.afterReference {
            someFields(it)
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }
            cascadeAllowed = fields.toSet()
        }
        return this
    }

    fun lock(lock: SqlLock = SqlLock.Update()): UpsertClause<T> {
        // An explicit probe lock must not disable optimistic locking on cached entity metadata.
        this.lock = lock
        return this
    }

    fun patch(vararg pairs: Pair<String, Any?>): UpsertClause<T> {
        pairs.forEach { (fieldName, value) ->
            val field = allFields.find { it.name == fieldName } ?: Field(fieldName)
            paramMapNew[field] = value
            conflictAssignmentValues[field] = value
            requestedUpdates += field
        }
        return this
    }

    fun set(newValue: ToSet<T, Unit>): UpsertClause<T> {
        newValue ?: throw EmptyFieldsException()
        pojo.afterSet {
            newValue(it)
            fields.forEach { field ->
                val value = fieldParamMap[field]
                paramMapNew[field] = value
                conflictAssignmentValues[field] = value
                requestedUpdates += field
            }
        }
        return this
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult {
        val dataSource = wrapper.orDefault()
        return build(dataSource).execute(dataSource)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosActionTask = build(wrapper)

    /**
     * Choose the dialect conflict statement or an existence probe. Keep the selected
     * columns and generated policy values local to this build so later previews cannot
     * replace a previously returned task's assignments or change cached metadata.
     */
    fun build(wrapper: KronosDataSourceWrapper? = null): KronosActionTask {
        val dataSource = wrapper.orDefault()
        prepareGeneratedPrimaryKey()

        // A patch changes the shape of an optional INSERT column. Decide inclusion
        // from this build's inputs, never by mutating the entity snapshot on a preview.
        val inputs = if (paramMapNew.isEmpty()) paramMap else paramMap.toMutableMap().also { values ->
            for ((key, value) in paramMapNew) {
                if (value.requiresUpsertParameter()) values[key.name] = value
            }
        }
        // Policies can remove creation columns or append version columns. Neither a
        // second preview nor another entity may inherit those changes through metadata.
        val toInsertFields = allFields.filterTo(linkedSetOf()) { field ->
            if (field.primaryKey == PrimaryKeyType.IDENTITY && inputs[field.name] == null) return@filterTo false
            field.isColumn && (inputs[field.name] != null || field.defaultValue == null)
        }
        val toUpdateFields = requestedUpdates.ifEmpty { allFields }.toLinkedSet()
        val fieldMap = metadata.fieldMap

        // A row may contain many columns. Collect membership once, preserving the source
        // map's iteration order and explicit nulls when building the execution-local map.
        val boundNames = buildSet {
            for (field in toUpdateFields) add(field.name)
            for (field in toInsertFields) add(field.name)
            for (field in onFields) add(field.name)
        }
        val paramMap = inputs.filterTo(linkedMapOf()) { it.key in boundNames }

        if (onConflict) {
            createTimeStrategy?.execute(true) { field, value ->
                toInsertFields += field
                toUpdateFields -= field
                paramMap[field.name] = value
            }

            updateTimeStrategy?.execute(true) { field, value ->
                toInsertFields += field
                toUpdateFields += field
                paramMap[field.name] = value
            }

            logicDeleteStrategy?.execute(defaultValue = false) { field, _ ->
                toInsertFields += field
                toUpdateFields += field
                paramMap[field.name] = false
            }

            var versionField: Field? = null
            optimisticStrategy?.execute(defaultValue = 0) { field, value ->
                toInsertFields += field
                toUpdateFields += field
                paramMap[field.name] = value
                paramMap["${field.name}2PlusNew"] = PreparedValue(
                    value = 1,
                    sourceType = typeOf<Int>(),
                    kind = PreparedValueKind.READY_DATABASE_VALUE
                )
                versionField = field
            }

            val conflictFields = inferConflictFields(paramMap)
            val parameterFields = linkedMapOf<String, Field>()
            val slots = SqlSlotBindings()
            val statement = toSqlUpsertStatement(
                paramMap,
                parameterFields,
                dataSource,
                conflictFields,
                toInsertFields, toUpdateFields,
                requireConflictTarget = true,
                versionField = versionField,
                slots = slots
            )
            val bindings = if (parameterFields.isEmpty()) fieldMap else fieldMap + parameterFields
            val rendered = renderStatement(dataSource, statement, paramMap, bindings, slots.takeUnless { it.isEmpty })
            val jdbcTypeHints = (toInsertFields + toUpdateFields + onFields).jdbcNullParameterTypeHints(rendered.parameters)
            return KronosAtomicActionTask(
                rendered.sql,
                rendered.parameters,
                operationType = KOperationType.UPSERT,
                statement = statement,
                stash = JdbcParameterTypeHints.stashFor(rendered.withSlotHints(slots, jdbcTypeHints)),
                listParameterOccurrences = rendered.listParameterOccurrences
            ).toKronosActionTask()
        } else {
            // A batch can omit on { ... } when each row supplies a complete key.
            // Both the probe and the update must use the very same per-row target.
            val probeFields = inferConflictFields(paramMap)
            require(probeFields.isNotEmpty() && probeFields.all { it.isColumn && it.name in paramMap }) {
                "A probe-based upsert requires on { ... } or a complete valued primary or unique key"
            }
            val tasks: List<KronosAtomicActionTask> = []
            val fallbackStatement = toSqlUpsertStatement(
                paramMap,
                linkedMapOf(),
                dataSource,
                probeFields,
                toInsertFields, toUpdateFields,
                requireConflictTarget = false
            )
            // The probe and the subsequent write must use the same key values even
            // when the builder is reused before a previously built task executes.
            val probeLock = lock ?: SqlLock.Update().takeIf { optimisticStrategy?.enabled != true }
            val assignments = conflictAssignmentValues.toMap()
            return tasks.toKronosActionTask().doBeforeExecute { dataSource ->
                val selectClause = pojo.selectWithType(targetType)
                    .cascade(enabled = false)
                    .lock(probeLock)
                    .apply {
                        with(context) {
                            setProjectionItems(
                                listOf(KTableForSelect.ProjectionItem.SelectItemValue(rawSqlSelectItem("1"))),
                                emptyList()
                            )
                            addFieldConditions(probeFields, paramMap)
                        }
                    }
                with(selectClause.context) {
                    logicDeleteStrategy = null
                }

                val fallbackTask = if (selectClause.firstOrNull<Int>(dataSource) != null) {
                    val updateClause = pojo.updateWithType(targetType).cascade(cascadeEnabled)
                        .apply {
                            with(context) {
                                cascadeAllowed = this@UpsertClause.cascadeAllowed
                                logicEnabled = false
                                restoreLogicDeleteOnUpdate = this@UpsertClause.logicDeleteStrategy?.enabled == true
                                andWhereAll(
                                    probeFields.map { field ->
                                        bind(field.name, paramMap[field.name], field, ParameterSource.Condition)
                                        field.mutationKey()
                                    }
                                )
                            }
                        }
                        .set {
                            toUpdateFields.forEach { field ->
                                val value = if (assignments.containsKey(field)) {
                                    assignments[field]
                                } else {
                                    paramMap[field.name]
                                }
                                setValue(field, value)
                            }
                        }
                    updateClause.build(dataSource)
                } else {
                    pojo.insert().cascade(cascadeEnabled)
                        .apply {
                            this@apply.cascadeAllowed = this@UpsertClause.cascadeAllowed
                            generatedPrimaryKey?.let { (field, value) ->
                                withPreparedPrimaryKey(field.name, value)
                            }
                        }
                        .build(dataSource)
                }
                appendPrepared(fallbackTask, dataSource) { task ->
                    task.copy(
                        operationType = KOperationType.UPSERT,
                        statement = fallbackStatement
                    )
                }
            }
        }
    }

    /** A nullable conflict assignment uses the rendered placeholder, independent of INSERT. */
    private fun RenderedSql.withSlotHints(slots: SqlSlotBindings, ordinary: Map<String, Int>): Map<String, Int> {
        var hints: MutableMap<String, Int>? = null
        for (occurrence in slotOccurrences) {
            if (parameters[occurrence.parameterName] != null) continue
            val binding = slots.binding(occurrence.slotRef, occurrence.occurrenceIndex)
            val type = binding.field?.jdbcNullType() ?: continue
            if (hints == null) hints = ordinary.toMutableMap()
            hints[occurrence.parameterName] = type
        }
        return hints ?: ordinary
    }

    private fun Any?.requiresUpsertParameter(): Boolean =
        this !is SqlExpr && this !is Field && this !is KronosFunctionExpr && this !is KSelectable<*>

    private fun prepareGeneratedPrimaryKey() {
        val primaryKey = metadata.primaryKey ?: return
        val currentValue = paramMap[primaryKey.name]
        val resolvedValue = primaryKey.resolveGeneratedPrimaryKeyValue(currentValue)
        if (resolvedValue != null) {
            paramMap[primaryKey.name] = resolvedValue
        }
        if (currentValue == null && resolvedValue != null) {
            generatedPrimaryKey = primaryKey to resolvedValue
        }
    }

    /** Attach conflict slots in final assignment order after policy filtering. */
    private fun toSqlUpsertStatement(
        parameterValues: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>,
        dataSource: KronosDataSourceWrapper,
        conflictFields: List<Field>,
        toInsertFields: Set<Field>,
        toUpdateFields: Set<Field>,
        requireConflictTarget: Boolean,
        versionField: Field? = null,
        slots: SqlSlotBindings = SqlSlotBindings()
    ): SqlDmlStatement.Upsert {
        require(!requireConflictTarget || conflictFields.isNotEmpty()) {
            "Unable to infer upsert conflict target for $tableName. Use on { ... } or define a valued primary/unique key."
        }
        val insertColumns = toInsertFields.map { field -> field.mutationTarget().identifier }
        val insertValues = toInsertFields.map { field ->
            field.mutationParameter()
        }
        val conflictColumns = conflictFields.map { field -> field.mutationTarget().identifier }
        val updatePairs = toUpdateFields.map { field ->
            val targetField = allFields.find { it.name == field.name } ?: field
            // Version increments refer to the current row. Ordinary captured values
            // use independent slots, even if an earlier subquery used the same site.
            if (versionField != null && field == versionField) {
                val increment = SqlExpr.Binary(
                    CompiledSqlAstCache.column("conflict_version", 0L, tableName, field.columnName),
                    SqlBinaryOperator.Plus,
                    SqlExpr.Parameter(SqlParameter.Named("${field.name}2PlusNew"))
                )
                return@map SqlUpdateSetPair(targetField.mutationTarget(), increment)
            }
            val assignment = conflictAssignmentValues[field]
            if (assignment is KTableForSet.CompiledAssignment) {
                return@map targetField.slotAssignment(assignment.attach(slots))
            }
            val value = assignment?.toUpsertAssignmentExpr(
                targetField,
                parameterValues,
                parameterFields,
                dataSource,
                slots
            )
                ?: return@map targetField.namedAssignment(targetField.name)
            SqlUpdateSetPair(targetField.mutationTarget(), value)
        }
        return SqlDmlStatement.Upsert(
            table = mutationTable(tableName),
            columns = insertColumns,
            values = insertValues,
            primaryKeys = conflictColumns,
            conflictTarget = SqlConflictTarget(columns = conflictColumns),
            action = SqlUpsertAction.Update(updatePairs)
        )
    }

    /**
     * Honor explicit selectors, including a null identity that can only take the INSERT
     * branch. Implicit targets require a complete valued key. Dropping a missing component
     * of a compound key would broaden both the existence probe and the resulting UPDATE.
     */
    private fun inferConflictFields(parameterValues: Map<String, Any?>): List<Field> {
        if (onFields.isNotEmpty()) return onFields.toList()

        val primary = allFields.filter { it.isColumn && it.primaryKey != PrimaryKeyType.NOT }
        if (primary.isNotEmpty()) {
            if (primary.all { parameterValues[it.name] != null }) return primary
        } else if (primaryKeyStrategy.enabled) {
            val key = primaryKeyStrategy.field
            val field = allFields.firstOrNull {
                it.isColumn && (it.name == key.name || it.columnName == key.columnName)
            }
            if (field != null && parameterValues[field.name] != null) return listOf(field)
        }

        // Resolve every declared part. An unknown or repeated column cannot become
        // a shorter, apparently unique key just because filtering left one valued field.
        for (index in metadata.tableIndexes) {
            if (!index.type.equals("UNIQUE", true) && !index.method.equals("UNIQUE", true)) continue
            val columns = index.columns
            if (columns.isEmpty()) continue
            val fields = columns.mapNotNull { metadata.fieldMap[it] }
            if (fields.size != columns.size || fields.distinctBy { it.columnName }.size != columns.size) continue
            if (fields.all { it.isColumn && parameterValues[it.name] != null }) return fields
        }
        return emptyList()
    }

    private fun Any?.toUpsertAssignmentExpr(
        targetField: Field,
        parameterValues: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>,
        dataSource: KronosDataSourceWrapper,
        slots: SqlSlotBindings
    ): SqlExpr =
        when (this) {
            is SqlExpr -> this
            is KronosFunctionExpr -> expr
            is Field -> CompiledSqlAstCache.column(
                "upsert_source", 0L,
                tableName = tableName.takeIf { it.isNotBlank() },
                columnName = columnName
            )
            is KSelectable<*> -> MutationSubqueries.expression(
                targetField.columnName,
                materializeSqlQuery(parameterValues, mutableMapOf(), dataSource, parameterFields, slots)
            )
            else -> targetField.mutationParameter()
        }

}
