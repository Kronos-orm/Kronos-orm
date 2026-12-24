@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.beans.task.TransactionScope
import com.kotlinorm.beans.task.executionTransactionScope
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KronosExecutionDataSource
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosResultColumnMetadata
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KronosQueryExecutionPlan
import com.kotlinorm.interfaces.KronosPhysicalRow
import com.kotlinorm.interfaces.KronosPhysicalValue
import com.kotlinorm.interfaces.KronosExecutionFirstResult
import com.kotlinorm.interfaces.KronosActionExecutionPlan
import com.kotlinorm.interfaces.KronosGeneratedKeyRequest
import com.kotlinorm.interfaces.KronosBatchExecutionPlan
import com.kotlinorm.interfaces.KronosTransactionOptions
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.utils.hasRegisteredKPojoFactory
import com.kotlinorm.utils.SUCCESS_NO_INFO
import com.kotlinorm.utils.createKPojo
import com.kotlinorm.utils.decodeDatabaseValue
import com.kotlinorm.utils.isKPojoType
import com.kotlinorm.utils.resolveRuntimeMetadata
import kotlin.reflect.KType

/** Kotlin shorthand for [KronosExecutionWrapper]. */
typealias KronosExecutionConnector = KronosExecutionWrapper

/** Adapts the shared ORM planner to an application-owned physical execution adapter. */
class KronosExecutionWrapper(val execution: KronosExecutionDataSource) : KronosRowMappingDataSourceWrapper {
    override val url: String get() = execution.identity.url ?: execution.identity.databaseName
    override val userName: String get() = execution.identity.userName.orEmpty()
    override val dbType get() = execution.identity.dbType
    override val capturesGeneratedKeysAtomically: Boolean get() = true

    override fun toList(task: KAtomicQueryTask): List<Any?> {
        val mapper = ResultMapper(task)
        return execution.toList(task.executionPlan(), mapper::map)
    }

    override fun first(task: KAtomicQueryTask): Any? {
        val mapper = ResultMapper(task)
        return when (val result = execution.first(task.executionPlan(), mapper::map)) {
            KronosExecutionFirstResult.Empty -> null
            is KronosExecutionFirstResult.Present -> result.value
        }
    }

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> =
        execution.toList(task.executionPlan()) { physical -> mapRow(physical, task, mapper) }

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> =
        when (val first = execution.first(task.executionPlan()) { physical -> mapRow(physical, task, mapper) }) {
            KronosExecutionFirstResult.Empty -> KronosRowFirstResult.Empty
            is KronosExecutionFirstResult.Present -> KronosRowFirstResult.Present(first.value)
        }

    private fun <T> mapRow(physical: KronosPhysicalRow, task: KAtomicQueryTask, mapper: (KronosRow) -> T): T {
        var active = true
        val rawValues = mutableMapOf<Int, Any?>()
        val decodedValues = mutableMapOf<Pair<Int, KType>, Any?>()
        val row = object : KronosRow() {
            override val rowNumber: Int get() { check(active); physical.requireActive(); return physical.rowNumber }
            override fun get(position: Int, targetType: KType): Any? {
                check(active) { "KronosRow is only valid while its mapper is running" }
                physical.requireColumnPosition(position)
                val key = position to targetType
                if (decodedValues.containsKey(key)) return decodedValues[key]
                val label = physical.columnLabel(position)
                val column = resultColumnForType(targetType, task.resultColumns.column(label), label)
                val raw = if (rawValues.containsKey(position)) rawValues[position] else {
                    physical.get(position).runtimeValue().also { rawValues[position] = it }
                }
                val value = if (column == null) raw else decodeDatabaseValue(raw, column, sqlDialect, label)
                return requireResultValueType(value, targetType, label).also { decodedValues[key] = it }
            }
            override fun get(label: String, targetType: KType): Any? = get(physical.columnPosition(label), targetType)
        }
        return try { mapper(row) } finally { active = false }
    }

    override fun update(task: KAtomicActionTask): Int {
        val parsed = task.parsed()
        val names = parsed.jdbcParamList.indices.map { "__kronos_p$it" }
        val result = execution.execute(KronosActionExecutionPlan(
            parsed.jdbcSql, names.zip(parsed.jdbcParamList.toList()).toMap(), task.operationType,
            task.generatedKeyField?.let { KronosGeneratedKeyRequest(it.columnName) }, names
        ))
        task.generatedKeys.clear()
        task.generatedKeys.addAll(result.generatedKeys)
        task.lastInsertId = result.lastInsertId
        return result.affectedRows
    }

    /**
     * Validate all rows before calling the adapter, then commit each ordered chunk in
     * the same transaction. Publish generated keys only after the final chunk succeeds.
     */
    override fun batchUpdate(task: KronosAtomicBatchTask): IntArray {
        val plan = task.planBatch()
        if (plan == null) {
            task.generatedKeys.clear()
            task.lastInsertId = null
            return intArrayOf()
        }
        val names = plan.names.indices.map { "__kronos_p$it" }
        val counts = IntArray(plan.size)
        val keys = mutableListOf<Any?>()
        var firstId: Long? = null
        // Adapter counts are chunk-local. Rebase each index before publishing the result.
        fun executeChunks() {
            for (chunk in plan.chunks) {
                val results = execution.executeBatch(KronosBatchExecutionPlan(
                    plan.jdbcSql, chunk.map { index -> names.zip(plan.values(index)).toMap() }, task.operationType,
                    task.generatedKeyField?.let { KronosGeneratedKeyRequest(it.columnName) }, names
                ))
                check(results.size == chunk.count()) { "Execution adapter returned an incomplete batch result" }
                results.forEachIndexed { offset, result ->
                    check(result.affectedRows >= 0 || result.affectedRows == SUCCESS_NO_INFO) {
                        "Batch entry ${chunk.first + offset} failed (update count ${result.affectedRows})"
                    }
                    counts[chunk.first + offset] = result.affectedRows
                    keys.addAll(result.generatedKeys)
                    if (firstId == null) firstId = result.lastInsertId
                }
            }
        }
        if (plan.chunks.size == 1) executeChunks() else execution.transact { executeChunks() }
        task.generatedKeys.clear()
        task.generatedKeys.addAll(keys)
        task.lastInsertId = firstId
        return counts
    }

    override fun <T> transact(isolation: TransactionIsolation?, timeout: Int?, block: TransactionScope.() -> T): T {
        require(isolation == null) { "Execution adapters do not expose JDBC isolation levels" }
        return execution.transact(KronosTransactionOptions(timeoutSeconds = timeout)) {
            executionTransactionScope(this).block()
        }
    }

    private fun KAtomicQueryTask.executionPlan(): KronosQueryExecutionPlan {
        val parsed = parsed()
        val names = parsed.jdbcParamList.indices.map { "__kronos_p$it" }
        return KronosQueryExecutionPlan(parsed.jdbcSql,
            names.zip(parsed.jdbcParamList.toList()).toMap(), operationType, targetTypeInfo,
            resultColumns.mapValues { (_, column) -> KronosResultColumnMetadata(
                column.typeInfo, column.storage, column.field?.name, column.columnLabel
            ) }, names)
    }

    private class PlannedColumn(
        val label: String,
        val property: String,
        val metadata: ResultColumnMetadata?
    )

    private inner class ResultMapper(private val task: KAtomicQueryTask) {
        private var columns: List<PlannedColumn>? = null
        private val instances = com.kotlinorm.utils.IdentityHashMap<KPojo, Unit>()
        private val mapShape = task.targetType.mapResultShapeOrNull(task.targetTypeInfo)
        fun map(row: KronosPhysicalRow): Any? {
            row.requireActive()
            val target = task.targetType
            if (mapShape != null) {
                return mapColumns(row) { label, position ->
                    mapShape.value(read(row, position, mapShape.column(label, task.resultColumns.column(label))), label)
                }
            }
            if (task.targetTypeInfo?.isKPojo == true || target.isKPojoType() || hasRegisteredKPojoFactory(target)) {
                val pojo = createKPojo(target)
                check(!instances.containsKey(pojo)) { "KPojo factory reused an instance across result rows" }
                instances[pojo] = Unit
                val plan = columns?.takeIf { cached ->
                    cached.size == row.columnCount && cached.indices.all { cached[it].label == row.columnLabel(it + 1) }
                } ?: planColumns(row, pojo).also { columns = it }
                val values = linkedMapOf<String, Any?>()
                plan.forEachIndexed { index, item ->
                    values[item.property] = read(row, index + 1, item.metadata)
                }
                return pojo.fromMapData<KPojo>(values)
            }
            require(row.columnCount > 0) { "Scalar result has no columns" }
            val label = row.columnLabel(1)
            val column = task.resultColumns.column(label) ?: task.resultColumns.values.singleOrNull()
            val metadata = resultColumnForType(target, column, label, task.targetTypeInfo)
            return requireResultValueType(read(row, 1, metadata), target, label)
        }

        /** Resolve labels against the current model once for consecutive rows of the same shape. */
        private fun planColumns(row: KronosPhysicalRow, pojo: KPojo): List<PlannedColumn> {
            val fields = pojo.resolveRuntimeMetadata().allColumns
            val seen = mutableSetOf<String>()
            return List(row.columnCount) { index ->
                val label = row.columnLabel(index + 1)
                require(seen.add(label)) { "Ambiguous row column label '$label'; use a physical row mapper" }
                val declared = task.resultColumns.column(label)
                val field = fields.resultField(label, declared?.field?.name)
                val metadata = field?.kType?.let { type ->
                    declared?.withTargetType(type, field.typeInfo) ?: ResultColumnMetadata(type, field, columnLabel = label)
                } ?: declared
                PlannedColumn(label, field?.name ?: label, metadata)
            }
        }

        private fun read(row: KronosPhysicalRow, position: Int, column: ResultColumnMetadata?): Any? {
            val value = row.get(position).runtimeValue()
            return if (column == null) value else decodeDatabaseValue(value, column, sqlDialect, row.columnLabel(position))
        }
    }
}

private fun Map<String, ResultColumnMetadata>.column(label: String): ResultColumnMetadata? =
    this[label] ?: entries.filter { it.key.equals(label, ignoreCase = true) }.singleOrNull()?.value

private inline fun mapColumns(row: KronosPhysicalRow, read: (String, Int) -> Any?): Map<String, Any?> {
    val result = linkedMapOf<String, Any?>()
    for (position in 1..row.columnCount) {
        val label = row.columnLabel(position)
        require(label !in result) { "Ambiguous row column label '$label'; use a physical row mapper" }
        result[label] = read(label, position)
    }
    return result
}

private fun KronosPhysicalValue.runtimeValue(): Any? = when (this) {
    KronosPhysicalValue.Null -> null
    is KronosPhysicalValue.Integer -> value
    is KronosPhysicalValue.Real -> value
    is KronosPhysicalValue.Text -> value
    is KronosPhysicalValue.Blob -> bytes
}

private fun List<com.kotlinorm.beans.dsl.Field>.resultField(label: String, declaredName: String?): com.kotlinorm.beans.dsl.Field? {
    firstOrNull { it.name == label || it.columnName == label }?.let { return it }
    val matches = filter { it.name.equals(label, ignoreCase = true) || it.columnName.equals(label, ignoreCase = true) }
    require(matches.size < 2) { "Ambiguous result field '$label'" }
    return matches.singleOrNull() ?: firstOrNull { it.name == declaredName }
}
