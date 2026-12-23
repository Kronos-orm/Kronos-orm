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
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** A null descriptor requests the physical value without logical decoding. */
internal class JdbcReadColumn(val position: Int, val label: String, val metadata: ResultColumnMetadata?)

/**
 * One cursor owns one compact layout. Bind only matched properties, retaining the
 * physical index even when a preceding driver label was skipped. Snapshot the setter
 * name at bind time because a later reader or factory can mutate field metadata.
 *
 * The arrays share a populated prefix so a wide projection needs neither one wrapper
 * per column nor a list-to-array copy. Repeated labels keep their assignment order.
 */
internal class JdbcEntityColumns(capacity: Int) {
    private val positions = IntArray(capacity)
    private val names = arrayOfNulls<String>(capacity)
    private val descriptors = arrayOfNulls<ResultColumnMetadata>(capacity)
    private var size = 0

    /** Publish a slot to the traversal only after all three entries are initialized. */
    fun bind(position: Int, name: String, metadata: ResultColumnMetadata) {
        positions[size] = position
        names[size] = name
        descriptors[size] = metadata
        size++
    }

    /** Iterate the bound prefix without allocating a tuple or looking up labels again. */
    inline fun forEach(assign: (Int, String, ResultColumnMetadata) -> Unit) {
        for (index in 0 until size) {
            assign(positions[index], names[index]!!, descriptors[index]!!)
        }
    }
}

/** Resolve the driver's labels once per result set, preserving declared conversion policy. */
internal fun ResultSet.mapColumns(
    shape: MapResultShape,
    declared: Map<String, ResultColumnMetadata>
): Array<JdbcReadColumn> {
    val driver = metaData
    return Array(driver.columnCount) { index ->
        val label = driver.getColumnLabel(index + 1)
        JdbcReadColumn(index + 1, label, shape.column(label, declared.columnMetadata(label)))
    }
}

/** Scalar queries may return a driver-specific alias for the sole planned column. */
internal fun ResultSet.scalarColumn(target: KType, declared: Map<String, ResultColumnMetadata>): JdbcReadColumn {
    val driver = metaData
    require(driver.columnCount > 0) { "Scalar result has no columns" }
    val label = driver.getColumnLabel(1)
    val source = declared.columnMetadata(label) ?: declared.values.singleOrNull()
    return JdbcReadColumn(1, label, resultColumnForType(target, source, label))
}

/**
 * Bind physical columns to entity properties after the first successful cursor advance.
 * Unknown columns must never trigger a physical read. Explicit field types take priority
 * over projection types, while storage and formatting stay with the declared column.
 */
internal fun ResultSet.entityColumns(
    fields: Map<String, Field>,
    declared: Map<String, ResultColumnMetadata>
): JdbcEntityColumns {
    val driver = metaData
    val count = driver.columnCount
    val columns = JdbcEntityColumns(count)
    for (position in 1..count) {
        val label = driver.getColumnLabel(position)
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
