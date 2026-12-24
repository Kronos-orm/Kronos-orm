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

package com.kotlinorm.orm.cascade

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.orm.cascade.NodeOfKPojo.Companion.toTreeNode
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.enums.ValueCodecOrigin
import com.kotlinorm.utils.codec.ValueCodecRegistry
import com.kotlinorm.utils.codec.ValueConversionRequest
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.resolvePrimaryKey

/**
 * Used to build a cascade insert clause.
 *
 * 构建级联插入子句。
 *
 * This object is used to construct a cascade insert clause for a database operation.
 * It contains a nested Counter class for counting operations, a nested ValidCascade data class for storing cascades and cascaded POJOs,
 * and several functions for building the cascade insert clause and generating SQL statements.
 *
 * The main function is build, which takes a POJO, a cascade flag, a list of allowed properties, and a root task,
 * and returns a KronosAtomicActionTask object representing the cascade insert operation.
 *
 * The other function is generateTask, which generates a task for the cascade insert operation.
 *
 */
object CascadeInsertClause {
    /**
     * Build a cascade insert clause.
     * 构建级联插入子句。
     *
     * @param cascade Whether the cascade is enabled.
     * @param cascadeAllowed The properties that are allowed to cascade.
     * @param pojo The POJO to insert.
     * @param rootTask The root task.
     * @return A KronosAtomicActionTask object representing the cascade insert operation.
     */
    fun <T : KPojo> build(
        cascade: Boolean,
        cascadeAllowed: Set<Field>?,
        pojo: T, rootTask: KronosAtomicActionTask
    ) =
        if (cascade && pojo.hasInsertCascadeValue(cascadeAllowed)) {
            generateTask(cascadeAllowed, pojo, rootTask)
        } else {
            rootTask.toKronosActionTask()
        }

    /**
     * Generate a task for the cascade insert operation.
     * 为级联插入操作生成任务。
     *
     * @param cascadeAllowed The properties that are allowed to cascade.
     * @param pojo The POJO to insert.
     * @param prevTask The previous task.
     * @return A KronosAtomicActionTask object representing the cascade insert operation.
     */
    private fun generateTask(
        cascadeAllowed: Set<Field>?,
        pojo: KPojo,
        prevTask: KronosAtomicActionTask
    ) = prevTask.apply {
        generatedKeyField = generatedKeyField ?: pojo.identityGeneratedKeyField()
    }.toKronosActionTask().doAfterExecute { wrapper ->
        //因为子插入任务需要等待父插入任务执行完毕，才能获取到父插入任务的主键值（若使用了自增主键），因此级联操作放在doAfterExecute中执行：
        val operationResult = this
        val pending = mutableListOf<KronosActionTask>()
        var batchParent: NodeOfKPojo? = null
        fun flush() {
            if (pending.isEmpty()) return
            pending.merge().execute(wrapper)
            pending.clear()
        }
        pojo.toTreeNode(NodeInfo(true), cascadeAllowed, KOperationType.INSERT) {
            val metadata = kPojo.resolveRuntimeMetadata()
            if(insertIgnore) return@toTreeNode // 若有子节点提升到本节点的父节点，在此层级不需要执行插入操作，而是在insertIgnore为true的子节点的下一层级执行插入操作
            val primaryKey = metadata.primaryKey ?: resolvePrimaryKey(metadata.kType, metadata.allColumns)
            val nodeOperationResult = if (kPojo !== pojo) {
                val task = kPojo.insert().cascade(enabled = false).withId().build(wrapper)
                // Preserve depth-first order and flush before any generated key or descendant is needed.
                if (data?.parent !== batchParent) flush()
                batchParent = data?.parent
                if (batchParent != null && primaryKey.primaryKey != PrimaryKeyType.IDENTITY &&
                    validCascades.none { dataMap[it.field.name].hasCascadeValue() }) {
                    pending.add(task)
                    if (pending.size == KronosAtomicBatchTask.MAX_ROWS) flush()
                    dataMap[primaryKey.name] = kPojo[primaryKey.name]
                    return@toTreeNode
                }
                flush()
                task.execute(wrapper)
            } else {
                operationResult
            }
            if (primaryKey.primaryKey == PrimaryKeyType.IDENTITY) {
                val lastInsertId = nodeOperationResult.lastInsertId
                val propName = primaryKey.name
                if (lastInsertId != null && lastInsertId != 0L && dataMap[propName] == null) { // 若自增主键值不为空且未被赋值
                    val typeSafeId = ValueCodecRegistry.convert(
                        ValueConversionRequest(
                            value = lastInsertId,
                            direction = ValueCodecDirection.DECODE,
                            origin = ValueCodecOrigin.MAP,
                            targetType = primaryKey.kType!!
                        )
                    ) // 获取自增主键值的类型安全值，如将Long转为Int/Short等
                    dataMap[propName] = typeSafeId // 将自增主键值赋给当前插入任务的数据映射
                    kPojo[propName] = typeSafeId // 将自增主键值赋给当前插入任务的POJO
                }
            }
            dataMap[primaryKey.name] = kPojo[primaryKey.name]
        }
        flush()
    }

    private fun KPojo.identityGeneratedKeyField(): Field? {
        val metadata = resolveRuntimeMetadata()
        val identity = metadata.primaryKey ?: resolvePrimaryKey(metadata.kType, metadata.allColumns)
        if (identity.primaryKey != PrimaryKeyType.IDENTITY) return null
        if (identity.defaultValue != null) return null
        if (toDataMap()[identity.name] != null) return null
        return identity
    }

    /**
     * Resolve allowed references in both ownership directions before reading entity values.
     * If no relationship can insert a child, avoid materializing the entire row a second time.
     */
    private fun KPojo.hasInsertCascadeValue(cascadeAllowed: Set<Field>?): Boolean {
        val metadata = resolveRuntimeMetadata()
        val tableName = metadata.tableName
        val allowed = cascadeAllowed
            ?.filter { it.tableName == tableName }
            ?.map { it.name }
            ?.toSet()
        val references = findValidRefs(
            metadata.kType,
            metadata.allFields,
            KOperationType.INSERT,
            allowed,
            cascadeAllowed.isNullOrEmpty()
        )
        if (references.isEmpty()) return false

        // Read one snapshot for all references, including reverse mappings on the same field.
        val dataMap = toDataMap()
        return references.any { validRef -> dataMap[validRef.field.name].hasCascadeValue() }
    }

    private fun Any?.hasCascadeValue(): Boolean =
        when (this) {
            null -> false
            is Collection<*> -> any { it is KPojo }
            else -> this is KPojo
        }
}
