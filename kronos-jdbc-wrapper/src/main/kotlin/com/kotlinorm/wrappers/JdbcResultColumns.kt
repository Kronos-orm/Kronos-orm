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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.ResultColumnMetadata
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** A null descriptor requests the physical value without logical decoding. */
internal class JdbcReadColumn(val position: Int, val label: String, val metadata: ResultColumnMetadata?)

/**
 * Bind every label before decoding starts. The usual entity projection needs only
 * the ordered descriptors: position is index + 1 and the JDBC label is the setter
 * name. Store exceptions only for gaps or aliases, including differences in case.
 */
internal class JdbcEntityColumns(capacity: Int) {
    private val descriptors = arrayOfNulls<ResultColumnMetadata>(capacity)
    val physicalCount: Int get() = descriptors.size
    private var positions: IntArray? = null
    private var setterNames: Array<String?>? = null
    private var size = 0

    /**
     * Compact matched columns into a prefix. When the first unknown column creates
     * a gap, preceding entries still have sequential one-based physical positions.
     * Keep the name observed at bind time even if a mapper later edits the Field.
     */
    fun bind(position: Int, name: String, metadata: ResultColumnMetadata) {
        if (position != size + 1) {
            // After the first gap every subsequent physical position also differs.
            val indices = positions ?: allocatePositions()
            indices[size] = position
        }
        // Preserve the field's exact String for custom setters, even for equal driver labels.
        if (name !== metadata.columnLabel || setterNames != null) {
            // Once a driver supplies a distinct String, materialize all names.
            // This keeps the sequential loop independent of label identity.
            val names = setterNames ?: arrayOfNulls<String>(descriptors.size).also { names ->
                for (index in 0 until size) names[index] = descriptors[index]!!.columnLabel!!
                setterNames = names
            }
            names[size] = name
        }
        descriptors[size++] = metadata
    }

    /** Only a sparse projection needs an index, and only its already bound prefix needs backfilling. */
    private fun allocatePositions(): IntArray {
        val indices = IntArray(descriptors.size)
        for (index in 0 until size) indices[index] = index + 1
        positions = indices
        return indices
    }

    /**
     * Consecutive columns need no physical index lookup. JDBC labels may be
     * aliases or simply distinct String instances with the same spelling.
     */
    val isDense: Boolean get() = positions == null

    /** Physical bindings belong to this cursor and are needed only after the first row. */
    var physical: Array<JdbcPhysicalColumn>? = null
        private set

    /** Bind only the selected prefix. Unknown trailing columns remain completely unread. */
    fun bindPhysicalColumns(driver: ResultSetMetaData, context: KronosStatementContext) {
        if (!isDense) return
        physical = context.withPhysicalMetadata { db ->
            Array(size) { index ->
                val descriptor = requireNotNull(descriptors[index])
                val setter = setterNames?.get(index) ?: requireNotNull(descriptor.columnLabel)
                JdbcPhysicalColumn(setter, index + 1, driver.physicalGetter(db, index + 1), descriptor)
            }
        }
    }

    /** The caller checks [isDense] before entering this loop. */
    inline fun forEachDense(assign: (Int, String, ResultColumnMetadata) -> Unit) {
        val names = setterNames
        if (names == null) {
            for (index in 0 until size) {
                val metadata = descriptors[index]!!
                assign(index + 1, metadata.columnLabel!!, metadata)
            }
        } else {
            for (index in 0 until size) assign(index + 1, names[index]!!, descriptors[index]!!)
        }
    }

    /** Skip unknown columns entirely and retain repeated assignments in their physical order. */
    inline fun forEach(assign: (Int, String, ResultColumnMetadata) -> Unit) {
        val indices = positions
        val aliases = setterNames
        for (index in 0 until size) {
            val metadata = descriptors[index]!!
            assign(indices?.get(index) ?: (index + 1), aliases?.get(index) ?: metadata.columnLabel!!, metadata)
        }
    }
}

/** Resolve the driver's labels once per result set, preserving declared conversion policy. */
internal fun ResultSetMetaData.mapColumns(
    shape: MapResultShape,
    declared: Map<String, ResultColumnMetadata>
): Array<JdbcReadColumn> {
    return Array(columnCount) { index ->
        val label = getColumnLabel(index + 1)
        JdbcReadColumn(index + 1, label, shape.column(label, declared.columnMetadata(label)))
    }
}

/**
 * Bind the sole scalar target using the actual driver label. A rewritten SQL
 * alias may differ from its only declaration. A wider projection still needs
 * an exact or unambiguous case-insensitive match before using metadata.
 */
internal inline fun <R> ResultSet.withScalarColumn(
    target: KType,
    declared: Map<String, ResultColumnMetadata>,
    exact: Class<*>? = null,
    read: (String, ResultColumnMetadata?, ResultSetMetaData) -> R
): R {
    val driver = metaData
    require(driver.columnCount > 0) { "Scalar result has no columns" }
    val label = driver.getColumnLabel(1)
    return read(label, scalarMetadata(target, declared, exact, label), driver)
}

/**
 * Only Kotlin's empty singleton proves that there are no declarations without
 * observing a user map. For stable non-generic targets dispatch already resolved
 * the classifier, including the raw Any/Any? case. Keep the actual driver label
 * for codecs and errors even when there is no planned alias.
 */
private fun scalarMetadata(
    target: KType,
    declared: Map<String, ResultColumnMetadata>,
    exact: Class<*>?,
    label: String
): ResultColumnMetadata? {
    if (declared === emptyMap<String, ResultColumnMetadata>()) {
        if (exact == null) return resultColumnForType(target, null, label)
        return if (exact === Any::class.java) null else ResultColumnMetadata(target, columnLabel = label)
    }
    val source = declared[label] ?: declared.scalarFallback(label)
    return resultColumnForType(target, source, label)
}

/**
 * Some projection maps materialize entries on each iteration. If a single
 * fixed alias differs from an aggregate's driver label, case folding and
 * single-column fallback both resolve to that same declaration. Keep custom
 * maps' original lookup order, including their potentially mutable views.
 */
private fun Map<String, ResultColumnMetadata>.scalarFallback(label: String): ResultColumnMetadata? {
    if (!hasFixedResultLabels()) return caseInsensitiveValue(label) ?: values.singleOrNull()
    return when (size) {
        0 -> null
        1 -> values.first()
        else -> caseInsensitiveValue(label)
    }
}

/**
 * Bind physical columns to entity properties after the first successful cursor advance.
 * Unknown columns must never trigger a physical read. Explicit field types take priority
 * over projection types, while storage and formatting stay with the declared column.
 */
internal fun ResultSetMetaData.entityColumns(
    fields: Map<String, Field>,
    declared: Map<String, ResultColumnMetadata>
): JdbcEntityColumns {
    val count = columnCount
    val columns = JdbcEntityColumns(count)
    for (position in 1..count) {
        val label = getColumnLabel(position)
        val field = fields[label] ?: fields.caseInsensitiveValue(label) ?: continue
        val type = field.kType ?: if (field.serializable) {
            error("Serializable field '${field.name}' requires KType metadata for deserialization")
        } else {
            typeOf<Any?>()
        }
        // Preserve the field descriptor even for a raw Any property.
        val metadata = declared.columnMetadata(label)?.forResultLabel(label, type, field.typeInfo)
            ?: ResultColumnMetadata(type, field, columnLabel = label)
        columns.bind(position, field.name, metadata)
    }
    return columns
}

/** Prefer an exact driver label to any case-insensitive aliases. */
internal fun Map<String, ResultColumnMetadata>.columnMetadata(label: String): ResultColumnMetadata? =
    this[label] ?: caseInsensitiveValue(label)

/**
 * Multiple aliases may describe one property. Only construct the list of candidate
 * spellings when two different descriptors would make fallback ambiguous.
 */
private fun <T : Any> Map<String, T>.caseInsensitiveValue(label: String): T? {
    if (isEmpty()) return null
    var match: T? = null
    for ((key, value) in this) {
        if (!key.equals(label, ignoreCase = true)) continue
        if (match != null && match != value) {
            val labels = keys.filter { it.equals(label, ignoreCase = true) }.sorted()
            error("Ambiguous result column metadata for label '$label': $labels")
        }
        if (match == null) match = value
    }
    return match
}
