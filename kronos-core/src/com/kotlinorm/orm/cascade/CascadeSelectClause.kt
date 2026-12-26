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

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.logging.log
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.KronosQueryTask.Companion.toKronosQueryTask
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.QueryType.First
import com.kotlinorm.enums.QueryType.ToList
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.warnIfEnabled
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.selectWithType
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.utils.Extensions.patchTo
import com.kotlinorm.utils.LinkedHashSet
import com.kotlinorm.utils.RuntimeReentrantLock
import com.kotlinorm.utils.isDynamicKPojoMarker
import com.kotlinorm.utils.resolveRuntimeFields
import com.kotlinorm.utils.resolveRuntimeMetadata
import kotlin.reflect.KType

/**
 * Used to build a cascade select clause.
 *
 * This object is used to construct a cascade select clause for a database operation.
 *
 * 构建级联查询子句
 *
 * 该对象用于为数据库操作构建级联查询子句
 */
object CascadeSelectClause {
    private const val MAX_CASCADE_SELECT_PARAMETERS = 900

    private fun Field.matches(other: Field): Boolean =
        name == other.name && tableName == other.tableName

    private fun Collection<Field>.containsField(field: Field): Boolean =
        any { it.matches(field) }

    /**
     * Build a cascade select clause.
     *
     * 构建级联查询子句
     *
     * @param cascade Whether the cascade is enabled.
     * @param cascadeAllowed The properties that are allowed to cascade.
     * @param pojo The POJO to select.
     * @param rootTask The root task.
     * @param selectFields The fields to select.
     * @param operationType The operation type， the cascade operation type, may be Query, Delete, Update(Delete and Update operations need to cascade query)
     * @param cascadeSelectedProps The properties that have been selected for cascading, preventing infinite recursion.
     * @return A KronosQueryTask object representing the cascade select operation.
     */
    fun <T : KPojo> build(
        cascade: Boolean,
        cascadeAllowed: Set<Field>? = null,
        pojo: T,
        rootTask: KronosAtomicQueryTask,
        selectFields: LinkedHashSet<Field>,
        operationType: KOperationType,
        cascadeSelectedProps: Set<Field>
    ): KronosQueryTask = if (cascade) {
        buildForSelection(cascadeAllowed, pojo, rootTask, selectFields, emptyList(), operationType, cascadeSelectedProps)
    } else rootTask.toKronosQueryTask()

    /**
     * Resolve the live source once for this task, including a dynamically routed table.
     * Accept the projected and relation fields separately so a scalar query never copies
     * both collections into a temporary set just to check whether it can load relations.
     */
    internal fun buildForSelection(
        cascadeAllowed: Set<Field>?,
        pojo: KPojo,
        rootTask: KronosAtomicQueryTask,
        selectFields: Collection<Field>,
        cascadeFields: Collection<Field>,
        operationType: KOperationType,
        cascadeSelectedProps: Set<Field>
    ): KronosQueryTask {
        val task = rootTask.toKronosQueryTask()
        // Read both live getters once in metadata order. The row may have been routed
        // to a new shard since the query was constructed.
        val type = pojo.__kType
        val tableName = pojo.__tableName
        val allFields = pojo.resolveRuntimeFields(type, tableName)
        if (allFields.all { it.isColumn }) return task

        val selected = relationNames(tableName, cascadeAllowed, selectFields, cascadeFields)
        if (selected.isEmpty()) return task
        val relations = allFields.filter { !it.isColumn && it.name in selected }
        if (relations.isEmpty()) return task

        // Discover references only after selection: an unselected relation may have
        // no factory or deliberately unavailable type arguments.
        val references = findValidRefs(type, relations, operationType, selected, cascadeAllowed.isNullOrEmpty())
        val valid = if (operationType == KOperationType.SELECT) references else references.filterNot { it.mapperByThis }
        if (valid.isNotEmpty()) {
            task.attachRelations(tableName, valid, cascadeAllowed, cascadeSelectedProps, operationType)
        }
        return task
    }

    /**
     * A single allowed property needs only its name and owner. Never substitute the
     * projection when all entries belong to another table. Without an allowlist,
     * include both visible and relation-only properties in encounter order.
     */
    private fun relationNames(
        table: String,
        allowed: Set<Field>?,
        projected: Collection<Field>,
        relations: Collection<Field>
    ): Set<String> {
        if (allowed.isNullOrEmpty()) {
            val names = projected.mapTo(hashSetOf()) { it.name }
            return relations.mapTo(names) { it.name }
        }
        allowed.singleOrNull()?.let { field ->
            return if (field.tableName == table) setOf(field.name) else emptySet()
        }
        val names = hashSetOf<String>()
        for (field in allowed) if (field.tableName == table) names.add(field.name)
        return names
    }

    /**
     * Attach one loader for single-row and batch results. Collect the path shared by
     * sibling relations once, without changing the caller's selection or allowing a
     * nested query to mutate another query's path.
     */
    @Suppress("UNCHECKED_CAST")
    private fun KronosQueryTask.attachRelations(
        tableName: String,
        references: List<ValidCascade>,
        allowed: Set<Field>?,
        inherited: Set<Field>,
        operation: KOperationType
    ) {
        val selected = if (inherited.isEmpty()) emptyList() else inherited.filter { it.tableName == tableName }
        supportsKronosRowMapping = false
        doAfterQuery { queryType, wrapper ->
            // Only entity results participate. Empty batches and unmatched firstOrNull
            // must not allocate a path or execute any secondary query.
            val rows = when (queryType) {
                ToList -> this as List<KPojo>
                First -> listOf(this as KPojo? ?: return@doAfterQuery Unit)
                else -> return@doAfterQuery Unit
            }
            if (rows.isEmpty()) return@doAfterQuery Unit
            // A single root reference needs no mutable set, hash table or sibling merge.
            val path = if (inherited.isEmpty() && references.size == 1) {
                setOf(references.first().field)
            } else buildSet<Field> {
                addAll(inherited)
                references.mapTo(this) { it.field }
            }
            for (reference in references) {
                val field = reference.field
                if (selected.isNotEmpty() && !selected.containsField(field)) continue
                if (!allowed.isNullOrEmpty() && !allowed.containsField(field)) continue
                setValues(rows, field.name, reference, allowed, path, operation, wrapper)
            }
            Unit
        }
    }

    private val missingFieldLock = RuntimeReentrantLock()
    private val cascadeFieldNotFoundWarned = mutableSetOf<String>()

    /**
     * Load one relation for the materialized parent rows. A single parent uses
     * a patched query, multiple parents share IN or composite predicates.
     * Resolve the live property before choosing its shape because a projection
     * can omit the relation or map it to a different return type.
     */
    fun setValues(
        parentRows: List<KPojo>,
        prop: String,
        validRef: ValidCascade,
        cascadeAllowed: Set<Field>?,
        cascadeSelectedProps: Set<Field>,
        operationType: KOperationType,
        wrapper: KronosDataSourceWrapper
    ) {
        if (parentRows.isEmpty()) return
        val parent = parentRows.first()
        val field = parent.cascadeFields(operationType).firstOrNull { it.name == prop }
        if (field == null) {
            warnMissingField(parent, prop)
            return
        }

        // Resolve these values at dispatch time, before any parent export or child query.
        val collection = field.cascadeIsCollectionOrArray
        val type = requireNotNull(field.elementKType ?: field.kType) {
            "Missing Kotlin type metadata for cascade field ${field.name}."
        }
        val loader = RelationLoader(prop, validRef, collection, type, cascadeAllowed, cascadeSelectedProps, operationType, wrapper)
        loader.load(parentRows)
    }

    /** Missing DTO properties do not invalidate the rest of the result. Warn only once per property. */
    private fun warnMissingField(parent: KPojo, prop: String) {
        val key = "${parent::class.simpleName}.$prop"
        if (!missingFieldLock.withLock { cascadeFieldNotFoundWarned.add(key) }) return
        Kronos.logging.logger("CascadeSelectClause").warnIfEnabled {
            log {
                +"Cascade field '$prop' not found in ${parent::class.simpleName}, skipping cascade query. Consider disabling cascade for this query."
            }
        }
    }

    /**
     * A read needs the same field set as query selection, without looking up
     * indexes, primary keys and write strategies again. Dynamic rows still
     * resolve their instance metadata. Preserve the full preflight for writes.
     */
    private fun KPojo.cascadeFields(operation: KOperationType): Set<Field> =
        if (operation == KOperationType.SELECT) resolveRuntimeFields(__kType, __tableName)
        else resolveRuntimeMetadata().allFields

    /** Immutable settings for one invocation. Neither rows nor mutable query builders survive the call. */
    private class RelationLoader(
        val prop: String,
        val reference: ValidCascade,
        val collection: Boolean,
        val targetType: KType,
        val allowed: Set<Field>?,
        val path: Set<Field>,
        val operation: KOperationType,
        val wrapper: KronosDataSourceWrapper
    ) {
        private val mapping = reference.kCascade
        private val local = if (reference.mapperByThis) mapping.properties else mapping.targetProperties
        private val remote = if (reference.mapperByThis) mapping.targetProperties else mapping.properties

        /** Keep the simple scalar batch path independent of composite key construction. */
        fun load(rows: List<KPojo>) {
            when {
                rows.size == 1 -> loadOne(rows.first())
                local.size > 1 -> loadComposite(rows)
                else -> loadScalar(rows)
            }
        }

        /** Each chunk gets a fresh query with the same selection path and inherited write semantics. */
        private fun select(child: KPojo) = child.selectWithType(targetType).apply {
            context.operationType = operation
            context.cascadeAllowed = allowed
            context.cascadeSelectedProps = path
            if (operation == KOperationType.SELECT) cascade(false)
        }

        /** Match the mapping declaration order. A partial key leaves the original relation untouched. */
        private fun pairs(values: Map<String, Any?>): List<Pair<String, Any?>>? =
            mapping.targetProperties.indices.map { index ->
                remote[index] to (values[local[index]] ?: return null)
            }

        /** Single-parent relations keep their patched model and first-or-null behavior. */
        private fun loadOne(row: KPojo) {
            val keys = pairs(row.toDataMap()) ?: return
            val child = reference.refPojo.patchTo(reference.refPojo.__kType, *keys.toTypedArray())
            val fields = child.cascadeFields(operation).filter { field -> keys.any { it.first == field.name } }
            val query = select(child)
            query.context.addFieldConditions(fields, keys.toMap())
            row[prop] = if (collection) query.toList(wrapper) else query.firstOrNull(wrapper)
        }

        /**
         * A single page of consecutive Int parents can be addressed directly by row
         * position. Keep the original exported objects for IN binding, including codecs.
         * Any gap, duplicate, null or different type switches to normal key equality.
         */
        private fun loadScalar(rows: List<KPojo>) {
            val localName = local[0]
            val remoteName = remote[0]
            val iterator = rows.iterator()
            val expected = minOf(rows.size, MAX_CASCADE_SELECT_PARAMETERS)
            var groups: LinkedHashMap<Any, ScalarGroup>? = null
            if (collection && operation == KOperationType.SELECT && rows.size <= MAX_CASCADE_SELECT_PARAMETERS) {
                val keys = ArrayList<Int>(expected)
                val parents = ArrayList<KPojo>(expected)
                while (iterator.hasNext()) {
                    val parent = iterator.next()
                    val key = parent.__kExportValue(localName)
                    if (key is Int && (keys.isEmpty() || key.toLong() == keys.first().toLong() + keys.size)) {
                        keys.add(key)
                        parents.add(parent)
                        continue
                    }
                    // Replay the prefix without calling a user-defined exporter a second time.
                    val fallback = scalarGroups(expected)
                    for (i in keys.indices) fallback[keys[i]] = ScalarGroup(parents[i])
                    if (key != null) fallback.addParent(key, parent)
                    groups = fallback
                    break
                }
                if (groups == null) return loadConsecutive(parents, keys, remoteName)
            }

            val indexed = groups ?: scalarGroups(expected)
            for (parent in iterator) {
                val key = parent.__kExportValue(localName) ?: continue
                indexed.addParent(key, parent)
            }
            if (indexed.isEmpty()) return
            val child = reference.refPojo.patchTo(reference.refPojo.__kType)
            val field = child.cascadeFields(operation).first { it.name == remoteName }
            if (indexed.size <= MAX_CASCADE_SELECT_PARAMETERS) {
                groupChildren(indexed, fetchScalarChunk(child, field, indexed.keys), remoteName)
            } else {
                for (keys in indexed.keys.asSequence().chunked(MAX_CASCADE_SELECT_PARAMETERS)) {
                    // A non-injective codec can make one row appear in several queries.
                    // Attach it only in the chunk that owns its decoded key.
                    val chunk = keys.associateWith { indexed.getValue(it) }
                    groupChildren(chunk, fetchScalarChunk(child, field, keys), remoteName)
                }
            }
            // Even when a later chunk fails, no parent can observe partial results.
            for (group in indexed.values) group.assign(prop, collection)
        }

        /** Reserve at most one chunk at the standard load factor. SQL follows first occurrence order. */
        private fun scalarGroups(expected: Int) = LinkedHashMap<Any, ScalarGroup>(expected + (expected + 2) / HASH_CAPACITY_DIVISOR)

        /** Each repeated parent must receive exactly the same list instance as its first occurrence. */
        private fun MutableMap<Any, ScalarGroup>.addParent(key: Any, parent: KPojo) {
            val group = this[key]
            if (group == null) this[key] = ScalarGroup(parent) else group.addParent(parent)
        }

        /**
         * A dense key range replaces the hash table and per-key ScalarGroup objects.
         * Child key exports and encounter order stay intact even when the database
         * query can use a closed interval instead of enumerating the keys.
         */
        private fun loadConsecutive(parents: List<KPojo>, keys: List<Int>, remoteName: String) {
            val child = reference.refPojo.patchTo(reference.refPojo.__kType)
            val field = child.cascadeFields(operation).first { it.name == remoteName }
            val children = fetchConsecutiveChildren(child, field, keys)
            val buckets = arrayOfNulls<MutableList<KPojo>>(keys.size)
            val capacity = (children.size / keys.size).coerceIn(1, MAX_INITIAL_CHILD_CAPACITY)
            val start = keys.first().toLong()
            for (row in children) {
                val key = row.__kExportValue(remoteName) ?: continue
                // Widen before subtraction. Mixed or custom keys keep normal equality.
                val offset = if (key is Int) key.toLong() - start else key.hashCode().toLong() - start
                if (offset < 0 || offset >= keys.size) continue
                val index = offset.toInt()
                if (key !is Int && key != keys[index]) continue
                val matches = buckets[index] ?: ArrayList<KPojo>(capacity).also { buckets[index] = it }
                matches.add(row)
            }
            // Publish only when all exports succeeded, including the last child.
            for (i in parents.indices) parents[i][prop] = buckets[i].orEmpty()
        }

        /**
         * Use mean fan-out as a capacity hint only. Cap it at ArrayList's normal first
         * allocation so a skewed relation cannot force large buffers for tiny groups.
         * An unmatched parent still has no buffer, and to-one relations retain one row.
         */
        private fun groupChildren(groups: Map<Any, ScalarGroup>, children: List<KPojo>, remoteName: String) {
            val capacity = if (collection) (children.size / groups.size).coerceIn(1, MAX_INITIAL_CHILD_CAPACITY) else 0
            for (row in children) {
                val key = row.__kExportValue(remoteName) ?: continue
                groups[key]?.addChild(row, capacity)
            }
        }

        /**
         * Run the ordinary child planner and binder before choosing the physical predicate.
         * Both paths use the same typed query terminal as SelectClause.toList.
         */
        @Suppress("UNCHECKED_CAST")
        private fun fetchConsecutiveChildren(child: KPojo, field: Field, keys: List<Int>): List<KPojo> {
            val query = select(child)
            query.context.andWhereIn(field.columnName, field.name, keys)
            // A dynamic row can supply different physical metadata on each lookup.
            if (query.context.kType.isDynamicKPojoMarker()) return query.toList(wrapper)
            val task = query.build(wrapper).compactCascadeRange(wrapper, field, keys)
            return task.toList(wrapper, query.selectedType) as List<KPojo>
        }

        /** Bind directly in the child query so each chunk starts with its own parameter names. */
        private fun fetchScalarChunk(child: KPojo, field: Field, keys: Collection<Any>): List<KPojo> {
            val query = select(child)
            query.context.andWhereIn(field.columnName, field.name, keys)
            return query.toList(wrapper)
        }

        /**
         * Match complete tuples, never independent IN sets. Resolve remote descriptors
         * in declaration order before reading parents and respect the parameter limit
         * for the whole tuple. No assignment takes place if a later chunk fails.
         */
        private fun loadComposite(rows: List<KPojo>) {
            val child = reference.refPojo.patchTo(reference.refPojo.__kType)
            val fields = remote.map { name -> child.cascadeFields(operation).first { it.name == name } }
            val parents = linkedMapOf<CascadeKey, MutableList<KPojo>>()
            for (row in rows) {
                val keys = pairs(row.toDataMap()) ?: continue
                parents.getOrPut(CascadeKey(keys.map { it.second })) { ArrayList(1) }.add(row)
            }
            if (parents.isEmpty()) return

            val chunkSize = maxOf(1, MAX_CASCADE_SELECT_PARAMETERS / fields.size)
            val children = mutableMapOf<CascadeKey, MutableList<KPojo>>()
            for (keys in parents.keys.asSequence().chunked(chunkSize)) {
                // All members of a tuple must come from the same exported snapshot.
                // Only this chunk may contribute matches for the decoded key.
                val requested = if (parents.size <= chunkSize) parents.keys else keys.toHashSet()
                for (row in fetch(child, compositeFkCondition(fields, keys))) {
                    val values = row.toDataMap()
                    val key = CascadeKey(remote.map { values[it] })
                    if (key in requested) children.getOrPut(key) { ArrayList(1) }.add(row)
                }
            }
            assign(parents, children)
        }

        /** Bind each chunk independently. The next query starts from a clean parameter namespace. */
        private fun fetch(child: KPojo, condition: CascadeCondition): List<KPojo> {
            val query = select(child)
            query.context.andWhere(condition.expr, condition.parameters)
            return query.toList(wrapper)
        }

        /** Duplicates share the matched list. Missing keys produce an empty collection or null. */
        private fun <K> assign(parents: Map<out K, List<KPojo>>, children: Map<K, List<KPojo>>) {
            for ((key, rows) in parents) {
                val matched = children[key].orEmpty()
                for (row in rows) {
                    row[prop] = if (collection) matched else matched.firstOrNull()
                }
            }
        }
    }

    private data class CascadeKey(val values: List<Any?>)

    private data class CascadeCondition(
        val expr: SqlExpr,
        val parameters: Map<String, Any?>
    )

    /**
     * One scalar foreign key normally has one parent. Allocate a duplicate list only
     * on a repeated key, and retain only the first match for a to-one relation.
     * Collections retain the exact encounter order and list identity for duplicate parents.
     */
    private class ScalarGroup(private val firstParent: KPojo) {
        private var duplicates: MutableList<KPojo>? = null
        private var firstChild: KPojo? = null
        private var children: MutableList<KPojo>? = null

        fun addParent(row: KPojo) {
            val others = duplicates ?: ArrayList<KPojo>(1).also { duplicates = it }
            others.add(row)
        }

        /** Only collection mappings request storage. A zero capacity represents a to-one relation. */
        fun addChild(row: KPojo, capacity: Int) {
            if (capacity > 0) {
                val matches = children ?: ArrayList<KPojo>(capacity).also { children = it }
                matches.add(row)
            } else if (firstChild == null) {
                firstChild = row
            }
        }

        fun assign(prop: String, collection: Boolean) {
            val value: Any? = if (collection) children.orEmpty() else firstChild
            firstParent[prop] = value
            duplicates?.forEach { it[prop] = value }
        }
    }

    /** Preserve tuple boundaries by OR-ing complete AND expressions, one per key. */
    private fun compositeFkCondition(fields: List<Field>, keys: List<CascadeKey>): CascadeCondition {
        val parameters = linkedMapOf<String, Any?>()
        val keyExpressions = keys.mapIndexed { keyIndex, key ->
            fields.mapIndexed { fieldIndex, field ->
                val parameterName = suffixedParameterName(field.name, keyIndex)
                parameters[parameterName] = key.values[fieldIndex]
                SqlExpr.Binary(
                    SqlExpr.Column(columnName = field.columnName),
                    SqlBinaryOperator.Equal,
                    SqlExpr.Parameter(SqlParameter.Named(parameterName))
                )
            }.andAll()
        }
        return CascadeCondition(keyExpressions.orAll(), parameters)
    }

    private fun suffixedParameterName(baseName: String, index: Int): String =
        if (index == 0) baseName else "$baseName@$index"

    private fun List<SqlExpr>.andAll(): SqlExpr =
        drop(1).fold(first()) { left, right -> SqlExpr.Binary(left, SqlBinaryOperator.And, right) }

    private fun List<SqlExpr>.orAll(): SqlExpr =
        drop(1).fold(first()) { left, right -> SqlExpr.Binary(left, SqlBinaryOperator.Or, right) }
}

private const val HASH_CAPACITY_DIVISOR = 3
private const val MAX_INITIAL_CHILD_CAPACITY = 10
