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

package com.kotlinorm.utils

/**
 * Allocate an independent, insertion-ordered mutable snapshot for generated toDataMap().
 * The hint is the initial map capacity, not a limit on later additions. Platform
 * implementations keep small key lookups independent of iteration and mutation.
 */
fun generatedEntityMap(capacity: Int): MutableMap<String, Any?> = newEntitySnapshot(capacity)

internal expect fun newEntitySnapshot(capacity: Int): MutableMap<String, Any?>

/** Platform snapshots can isolate a callback's writes without materializing map entries. */
internal interface CopyableEntitySnapshot {
    fun mutableCopy(): MutableMap<String, Any?>
}

/**
 * A generated entity exports properties in declaration order. INSERT may ask for a
 * value by that ordinal only if the current key matches. Omitted columns, reordered
 * metadata and live map views must continue to resolve by property name.
 */
internal interface OrderedEntitySnapshot {
    fun valueAtOrByName(index: Int, name: String): Any?
}

/** Manual entities and ordinary maps retain the standard insertion-ordered shallow copy. */
internal fun Map<String, Any?>.copySourceValues(): MutableMap<String, Any?> =
    if (this is CopyableEntitySnapshot) mutableCopy() else toMutableMap()

/**
 * Compiler-only initialization of an unpublished snapshot with distinct property names.
 * The caller must own the new map and prove uniqueness before the first append. Ordinary
 * mutations, including replacements after toDataMap returns, always use MutableMap.put.
 */
fun appendGeneratedEntityField(snapshot: MutableMap<String, Any?>, name: String, value: Any?) =
    appendDistinctField(snapshot, name, value)

internal expect fun appendDistinctField(snapshot: MutableMap<String, Any?>, name: String, value: Any?)
