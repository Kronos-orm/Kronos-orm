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

package com.kotlinorm.orm.update

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeUpdateClause
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.orm.sql.toSqlExpr
import com.kotlinorm.orm.sql.toSqlParameterEq
import com.kotlinorm.orm.statement.OrmContext
import com.kotlinorm.orm.statement.OrmDmlRenderer
import com.kotlinorm.orm.statement.ParameterSource
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSet
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.toLinkedSet
import kotlin.jvm.JvmName
import kotlin.reflect.KType

class UpdateClause<T : KPojo>(
    pojo: T,
    private val targetType: KType,
    setUpdateFields: ToSelect<T, Any?> = null
) {
    private val metadata = pojo.resolveRuntimeMetadata()
    internal val context = OrmContext(
        pojo = pojo,
        kType = metadata.kType,
        tableName = metadata.tableName,
        declaredTableName = metadata.allColumns.firstOrNull { it.tableName.isNotBlank() }?.tableName
            ?: metadata.tableName,
        operationType = KOperationType.UPDATE,
        fields = metadata.allColumns,
        allFields = metadata.allFields.toList(),
        fieldMap = metadata.fieldMap,
        createTimeStrategy = metadata.createTimeStrategy,
        updateTimeStrategy = metadata.updateTimeStrategy,
        logicDeleteStrategy = metadata.logicDeleteStrategy,
        optimisticLockStrategy = metadata.optimisticLockStrategy
    )
    private val planner = UpdatePlanner(context)
    private var assignmentParameterCounter: MutableMap<String, Int>? = null

    init {
        if (setUpdateFields != null) {
            context.pojo.afterSelect { selectTable ->
                setUpdateFields(selectTable)
                fields.forEach { field ->
                    val parameterName = "${field.name}New"
                    context.bind(parameterName, context.sourceValues[field.name], field, ParameterSource.Assignment)
                    context.set(field, SqlExpr.Parameter(SqlParameter.Named(parameterName)))
                }
            }
        }
    }

    /**
     * Capture an ordinary single assignment directly after the callback. Multiple
     * assignments still use a snapshot because materializing a nested query can
     * execute arbitrary user code. Arithmetic updates keep their original precedence.
     */
    fun set(newValue: ToSet<T, Unit>): UpdateClause<T> {
        newValue ?: throw EmptyFieldsException()
        context.pojo.afterSet {
            newValue(it)
            if (fields.size == 1 && plusAssignFields.isEmpty() && minusAssignFields.isEmpty()) {
                val field = fields.single()
                assignValue(field, fieldParamMap)
                return@afterSet
            }
            // Resolve arithmetic operations before executing any expression callbacks.
            val plusAssignMap = plusAssignFields.toMap()
            val minusAssignMap = minusAssignFields.toMap()
            fields.toList().forEach { field ->
                when {
                    plusAssignMap.containsKey(field) -> {
                        val parameterName = "${field.name}2PlusNew"
                        context.bind(parameterName, plusAssignMap[field], field, ParameterSource.Assignment)
                        context.set(
                            field,
                            SqlExpr.Binary(
                                field.toSqlExpr(false),
                                SqlBinaryOperator.Plus,
                                SqlExpr.Parameter(SqlParameter.Named(parameterName))
                            )
                        )
                    }

                    minusAssignMap.containsKey(field) -> {
                        val parameterName = "${field.name}2MinusNew"
                        context.bind(parameterName, minusAssignMap[field], field, ParameterSource.Assignment)
                        context.set(
                            field,
                            SqlExpr.Binary(
                                field.toSqlExpr(false),
                                SqlBinaryOperator.Minus,
                                SqlExpr.Parameter(SqlParameter.Named(parameterName))
                            )
                        )
                    }

                    else -> assignValue(field, fieldParamMap)
                }
            }
        }
        return this
    }

    /** Bind literal values only; a SQL expression or subquery supplies its own parameters. */
    private fun assignValue(field: Field, values: Map<Field, Any?>) {
        val name = "${field.name}New"
        val value = values[field]
        context.set(field, assignmentValueExpression(value, name, ParameterSource.Assignment))
        context.bindValueIfNeeded(name, value, field, ParameterSource.Assignment)
    }

    fun cascade(enabled: Boolean): UpdateClause<T> {
        context.cascadeEnabled = enabled
        return this
    }

    fun cascade(someFields: ToReference<T, Any?>): UpdateClause<T> {
        someFields ?: throw EmptyFieldsException()
        context.cascadeEnabled = true
        context.pojo.afterReference {
            someFields(it)
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }
            context.cascadeAllowed = fields.toSet()
        }
        return this
    }

    fun by(someFields: ToSelect<T, Any?>): UpdateClause<T> {
        someFields ?: throw EmptyFieldsException()
        context.pojo.afterSelect {
            someFields(it)
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }
            context.andWhereAll(fields.map { field ->
                context.bind(field.name, context.sourceValues[field.name], field, ParameterSource.Condition)
                field.toSqlParameterEq(field.name)
            })
        }
        return this
    }

    /**
     * Capture the supplied predicate before adding it to this update. Check the new capture
     * independently from any earlier by or where clause so a missing predicate cannot hide
     * behind fields that were already bound. A compiled condition may explicitly yield no SQL.
     */
    fun where(updateCondition: ToFilter<T, Boolean?>? = null): UpdateClause<T> {
        if (updateCondition != null) context.captureCondition(updateCondition)
        return this
    }

    fun patch(vararg pairs: Pair<String, Any?>): UpdateClause<T> {
        pairs.forEach { (fieldName, value) ->
            val field = context.fields.firstOrNull { it.name == fieldName || it.columnName == fieldName } ?: return@forEach
            val parameterName = "${field.name}New"
            context.set(field, assignmentValueExpression(value, parameterName, ParameterSource.Patch))
            context.bindValueIfNeeded(parameterName, value, field, ParameterSource.Patch)
        }
        return this
    }

    /**
     * Only a subquery needs to rename collisions with existing parameters. Keep its
     * counter across assignments so later subqueries cannot reuse an earlier name.
     */
    private fun assignmentValueExpression(value: Any?, parameterName: String, source: ParameterSource): SqlExpr {
        if (value !is KSelectable<*>) return context.valueExpression(value, parameterName)

        val parameters = context.parameterValues().toMutableMap()
        val existingNames = parameters.keys.toSet()
        val parameterFields = linkedMapOf<String, Field>()
        val query = value.materializeSqlQuery(
            parameters,
            assignmentParameterCounter ?: mutableMapOf<String, Int>().also { assignmentParameterCounter = it },
            parameterFields = parameterFields
        )
        parameters.forEach { (name, parameterValue) ->
            if (name !in existingNames) {
                context.bind(name, parameterValue, parameterFields[name], source)
            }
        }
        return SqlExpr.Subquery(query)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosActionTask = build(wrapper)

    /**
     * Apply column strategies before rendering. When cascade loading is disabled,
     * skip resolving every SET target back to its mapped field. The normal task
     * wrapper retains transaction, event and JDBC null-binding behavior.
     */
    fun build(wrapper: KronosDataSourceWrapper? = null): KronosActionTask {
        val sqlStatement = planner.plan(wrapper.orDefault())
        val rootTask = OrmDmlRenderer.render(context, wrapper, sqlStatement)
        // Custom Field subclasses may observe columnName reads during target resolution.
        if (!context.cascadeEnabled && context.fields.all { it::class == Field::class }) {
            return rootTask.toKronosActionTask()
        }

        // The cascade needs the physical target after strategy additions and removals.
        val toUpdateFields = context.setPairs.mapNotNull { pair ->
            val column = (pair.target as? SqlAssignmentTarget.Column)?.identifier?.last ?: return@mapNotNull null
            context.fields.find { it.columnName == column }
        }.toLinkedSet()
        return CascadeUpdateClause.build(
            context.cascadeEnabled,
            context.cascadeAllowed,
            context.pojo,
            targetType,
            rootTask.paramMap,
            toUpdateFields,
            context.where,
            rootTask
        )
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult {
        return build(wrapper).execute(wrapper)
    }
}
