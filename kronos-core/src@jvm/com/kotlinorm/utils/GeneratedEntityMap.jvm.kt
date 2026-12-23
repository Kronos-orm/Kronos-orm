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

import java.io.Serializable

/** FIR rounds up by 4/3, so a capacity of six covers four exported properties. */
internal actual fun newEntitySnapshot(capacity: Int): MutableMap<String, Any?> =
    if (capacity in 1..6) SmallEntitySnapshot() else LinkedHashMap(capacity)

/** Only the compiler's private, fresh snapshot has a proven distinct field sequence. */
internal actual fun appendDistinctField(snapshot: MutableMap<String, Any?>, name: String, value: Any?) {
    if (snapshot is SmallEntitySnapshot) snapshot.appendDistinct(name, value)
    else snapshot[name] = value
}

/**
 * Cascade loading reads a single key from each child snapshot. Store up to four
 * name/value pairs in order and avoid one hash node per field for this common use.
 * All fields are still exported eagerly, including nulls and ignored-key omissions.
 *
 * On iteration or growth, switch permanently to one LinkedHashMap. Its live views,
 * entry setters and iterator removals then see all later writes. As with LinkedHashMap,
 * clients must synchronize concurrent mutations themselves.
 */
private class SmallEntitySnapshot : AbstractMutableMap<String, Any?>(), Serializable {
    @Volatile private var compact: Array<Any?>? = arrayOfNulls(8)
    private var used = 0
    @Volatile private var expanded: LinkedHashMap<String, Any?>? = null

    override val size: Int get() = expanded?.size ?: used / 2

    override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
        get() = fullMap().entries

    /** Only compare keys in the occupied prefix. Values may be null. */
    private fun Array<Any?>.indexOfKey(key: String): Int {
        var i = 0
        while (i < used) {
            if (this[i] == key) return i
            i += 2
        }
        return -1
    }

    /**
     * Generated export has no aliases or callbacks into the new map. Fill slots directly
     * until capacity is exhausted. Keep the ordinary map path for larger exports or views.
     */
    fun appendDistinct(name: String, value: Any?) {
        val slots = compact
        if (slots == null || used == slots.size) {
            fullMap()[name] = value
            return
        }
        slots[used++] = name
        slots[used++] = value
    }

    override fun containsKey(key: String): Boolean = compact?.let { it.indexOfKey(key) >= 0 } ?: fullMap().containsKey(key)

    override fun get(key: String): Any? {
        val slots = compact ?: return fullMap()[key]
        val index = slots.indexOfKey(key)
        return if (index < 0) null else slots[index + 1]
    }

    /**
     * Replacing a key keeps its original position. Grow only for a genuinely
     * new key so replacing the fourth field never materializes a hash table.
     */
    override fun put(key: String, value: Any?): Any? {
        val slots = compact ?: return fullMap().put(key, value)
        val index = slots.indexOfKey(key)
        if (index >= 0) {
            val old = slots[index + 1]
            slots[index + 1] = value
            return old
        }
        if (used == slots.size) return fullMap().put(key, value)
        slots[used++] = key
        slots[used++] = value
        return null
    }

    /**
     * Concurrent read-only callers may request views simultaneously. Publish a
     * complete map once and keep the original slots intact for in-flight readers.
     */
    private fun fullMap(): LinkedHashMap<String, Any?> = expanded ?: synchronized(this) {
        expanded ?: LinkedHashMap<String, Any?>(8).also { map ->
            val slots = checkNotNull(compact)
            var i = 0
            while (i < used) {
                map[slots[i] as String] = slots[i + 1]
                i += 2
            }
            expanded = map
            // Readers already holding a local array can finish without retaining old values.
            compact = null
        }
    }

    /** Retain the standard serialized representation and omit superseded slot values. */
    private fun writeReplace(): Any = fullMap()
}
