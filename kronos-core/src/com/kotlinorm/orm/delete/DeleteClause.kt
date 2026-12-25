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

package com.kotlinorm.orm.delete

import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.beans.task.executeSingleAction
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeDeleteClause
import com.kotlinorm.orm.statement.OrmContext
import com.kotlinorm.orm.statement.OrmDmlRenderer
import com.kotlinorm.orm.statement.ParameterSource
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.resolveRuntimeMetadata
import kotlin.jvm.JvmName
import kotlin.reflect.KType

class DeleteClause<T : KPojo>(pojo: T, private val targetType: KType) {
    private val metadata = pojo.resolveRuntimeMetadata()
    internal val context = OrmContext(
        pojo = pojo,
        kType = metadata.kType,
        tableName = metadata.tableName,
        declaredTableName = metadata.allColumns.firstOrNull { it.tableName.isNotBlank() }?.tableName
            ?: metadata.tableName,
        operationType = KOperationType.DELETE,
        fields = metadata.allColumns,
        fieldMap = metadata.fieldMap,
        updateTimeStrategy = metadata.updateTimeStrategy,
        logicDeleteStrategy = metadata.logicDeleteStrategy,
        optimisticLockStrategy = metadata.optimisticLockStrategy
    )

    fun logic(enabled: Boolean = true): DeleteClause<T> {
        context.logicEnabled = enabled
        return this
    }

    /**
     * 根据指定的字段构建删除语句的条件部分。
     *
     * @param someFields KTableField类型，表示要用于删除条件的字段。不可为null。
     * @return DeleteClause类型，表示构建完成的删除语句实例。
     * @throws EmptyFieldsException 如果someFields为空或者最终没有有效的字段用于构建条件时抛出。
     */
    fun by(someFields: ToSelect<T, Any?>): DeleteClause<T> {
        // 检查传入的someFields是否为null，若为null则抛出异常
        if (someFields == null) throw EmptyFieldsException()
        context.pojo.afterSelect {
            someFields(it)
            // 若fields为空，则抛出异常，表示需要至少一个字段来构建删除条件
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }

            context.bindKeys(fields)
        }
        return this
    }

    fun cascade(enabled: Boolean): DeleteClause<T> {
        context.cascadeEnabled = enabled
        return this
    }

    fun cascade(someFields: ToReference<T, Any?>): DeleteClause<T> {
        if (someFields == null) throw EmptyFieldsException()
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

    /**
     * 构建删除语句的条件部分。
     *
     * 传入回调后先收集并检查本次谓词，再与已有条件合并。已编译条件可以按无值策略省略。
     * 未记录 SQL 谓词的回调会报错，避免删除范围意外扩大。
     *
     * @param deleteCondition 一个函数，用于定义删除操作的条件。该函数接收一个 [ToFilter] 类型的参数，
     *                        并返回一个 [Boolean?] 类型的值，用于指示是否满足删除条件。如果为 null，则表示删除所有数据。
     * @return [DeleteClause] 类型的实例，用于链式调用其它删除操作。
     */
    fun where(deleteCondition: ToFilter<T, Boolean?>? = null): DeleteClause<T> {
        if (deleteCondition != null) context.captureCondition(deleteCondition)
        return this
    }

    fun patch(vararg pairs: Pair<String, Any?>): DeleteClause<T> {
        pairs.forEach { (name, value) ->
            val field = context.fields.firstOrNull { it.name == name || it.columnName == name }
            context.bind(name, value, field, ParameterSource.Patch)
        }
        return this
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosActionTask = build(wrapper)

    /** An explicit build must expose a mutable task to callers adding hooks or merging statements. */
    fun build(wrapper: KronosDataSourceWrapper? = null): KronosActionTask =
        withDeleteTask(wrapper.orDefault(), single = { it.toKronosActionTask() }, action = { it })

    /**
     * Share the same physical or logical delete plan between preview and immediate execution.
     * Only the cascade planner can attach child queries and mutations here. When cascades are
     * disabled, the single atomic task already has the final SQL, parameter values and guards.
     */
    private inline fun <R> withDeleteTask(
        dataSource: KronosDataSourceWrapper,
        single: (KronosAtomicActionTask) -> R,
        action: (KronosActionTask) -> R
    ): R {
        val sqlStatement = DeletePlanner.plan(context, dataSource)
        val rootTask = OrmDmlRenderer.render(context, dataSource, sqlStatement)
        if (!context.cascadeEnabled) return single(rootTask)

        // A logical delete adds its own predicate during planning.
        val where = when (sqlStatement) {
            is SqlDmlStatement.Delete -> sqlStatement.where
            is SqlDmlStatement.Update -> sqlStatement.where
            else -> null
        }
        val cascade = CascadeDeleteClause.build(
            context.cascadeEnabled,
            context.cascadeAllowed,
            targetType,
            context.pojo,
            where,
            context.parameterValues(),
            sqlStatement is SqlDmlStatement.Update,
            rootTask,
            context.compiledSqlSlots.takeUnless { it.isEmpty }?.detachedCopy()
        )
        return action(cascade)
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    /** Both execution paths enter the wrapper transaction and dispatch normal action events. */
    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult {
        // Resolve a tenant once for SQL planning, transaction creation and cascade hooks.
        val dataSource = wrapper.orDefault()
        return withDeleteTask(dataSource, single = { it.executeSingleAction(dataSource) }, action = { it.execute(dataSource) })
    }
}
