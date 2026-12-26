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

/**
 * FIR passes ceil(4 * fieldCount / 3). Keep the four-field layout for small rows.
 * Up to 32 properties fit a compact row with a byte index. Larger exports retain
 * the ordinary map to bound probing and avoid relying on the caller's size hint.
 */
internal actual fun newEntitySnapshot(capacity: Int): MutableMap<String, Any?> = when (capacity) {
    in 1..SMALL_CAPACITY_LIMIT -> CompactEntitySnapshot()
    in (SMALL_CAPACITY_LIMIT + 1)..INDEXED_CAPACITY_LIMIT -> {
        val fields = capacity * LOAD_FACTOR_NUMERATOR / LOAD_FACTOR_DENOMINATOR
        CompactEntitySnapshot(arrayOfNulls(fields * 2))
    }
    else -> LinkedHashMap(capacity)
}

/**
 * Adopt the fresh Object[] emitted by FIR for a wide, distinct property list.
 * The caller supplies individual name/value arguments, never an existing array
 * or a spread. No user code can retain the array or observe a partial snapshot.
 * Values themselves keep their identity, just as with ordinary map insertion.
 *
 * Keep this ownership transfer internal to generated JVM code. Other platforms
 * continue to populate their own map through the common export functions.
 */
@JvmSynthetic
@PublishedApi
@Suppress("UNCHECKED_CAST")
internal fun generatedEntitySnapshot(vararg slots: Any?): MutableMap<String, Any?> {
    require(slots.size in (SMALL_ROW_SLOTS + 2)..MAX_ROW_SLOTS && slots.size % 2 == 0)
    // A narrower array would fail if a later patch changes a property's value type.
    require(slots.javaClass.componentType == Any::class.java)
    return CompactEntitySnapshot(slots as Array<Any?>, slots.size)
}

/** Only the compiler's private, fresh snapshot has a proven distinct field sequence. */
internal actual fun appendDistinctField(snapshot: MutableMap<String, Any?>, name: String, value: Any?) {
    if (snapshot is CompactEntitySnapshot) snapshot.appendDistinct(name, value)
    else snapshot[name] = value
}

/**
 * Store key/value pairs in declaration order without a hash node per field.
 * Small cascade snapshots need no index. Wider rows can also bind out of order.
 * All fields are still exported eagerly, including nulls and ignored-key omissions.
 *
 * On iteration or growth, switch permanently to one LinkedHashMap. Its live views,
 * entry setters and iterator removals then see all later writes. As with LinkedHashMap,
 * clients must synchronize concurrent mutations themselves.
 */
private class CompactEntitySnapshot(
    @Volatile private var compact: Array<Any?>? = arrayOfNulls(SMALL_ROW_SLOTS),
    private var used: Int = 0,
    @Volatile private var positions: ByteArray? = null
) : AbstractMutableMap<String, Any?>(), CopyableEntitySnapshot, OrderedEntitySnapshot, Serializable {
    @Volatile private var expanded: LinkedHashMap<String, Any?>? = null

    /**
     * Keep compact name/value slots private to each write predicate. Copying the slots preserves
     * insertion order and explicit nulls without expanding either side. Once a live view exists,
     * copy the current ordered map so entry updates and removals remain visible to later predicates.
     */
    override fun mutableCopy(): MutableMap<String, Any?> {
        val slots = compact ?: return LinkedHashMap(fullMap())
        return CompactEntitySnapshot(slots.copyOf(), used, positions?.copyOf())
    }

    override val size: Int get() = expanded?.size ?: used / 2

    override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
        get() = fullMap().entries

    /** Validate the property name before using the ordinal, including for explicit nulls. */
    override fun valueAtOrByName(index: Int, name: String): Any? {
        val slots = compact ?: return fullMap()[name]
        if (index in 0 until used / 2 && slots[index * 2] == name) return slots[index * 2 + 1]
        return get(name)
    }

    /**
     * Generated SELECT predicates can use only their captured arguments. An in-order
     * INSERT reads ordinals. Neither needs a hash index for the entity snapshot.
     * Build one on the first unordered lookup of a wide row, using this reader's
     * slots even if a concurrent view expansion has already detached the array.
     */
    private fun buildPositions(slots: Array<Any?>): ByteArray {
        // Reserve two buckets per field, rounded to a power of two. Read-only callers
        // may race to publish identical complete indexes. Mutations require exclusion.
        val index = ByteArray(Integer.highestOneBit(slots.size - 1) shl 1)
        var offset = 0
        while (offset < used) {
            index.record(slots[offset] as String, offset)
            offset += 2
        }
        positions = index
        return index
    }

    /** Store the offset plus one so a zero byte stays an unambiguous end marker. */
    private fun ByteArray.record(key: String, offset: Int) {
        val mask = size - 1
        var bucket = key.hashCode() and mask
        while (this[bucket].toInt() != 0) bucket = (bucket + 1) and mask
        this[bucket] = (offset + 1).toByte()
    }

    /**
     * Bucket zero means absent, otherwise it stores the key offset plus one (1..63).
     * Compare the actual name on collisions. Compact rows only append or replace,
     * so probes terminate at the first unused bucket without deletion markers.
     */
    private fun Array<Any?>.indexOfKey(key: String): Int {
        val index = positions ?: if (used > SMALL_ROW_SLOTS) buildPositions(this) else null
        if (index != null) {
            val mask = index.size - 1
            var bucket = key.hashCode() and mask
            while (true) {
                val offset = index[bucket].toInt() - 1
                if (offset < 0 || this[offset] == key) return offset
                bucket = (bucket + 1) and mask
            }
        }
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
        append(slots, name, value)
    }

    /** Both generated and ordinary insertions register the key before exposing its value. */
    private fun append(slots: Array<Any?>, name: String, value: Any?) {
        positions?.record(name, used)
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
        append(slots, key, value)
        return null
    }

    /**
     * A JOIN merges several current row exports. Reading the source's entry view
     * would expand it solely for that copy. Instead walk its published prefix in
     * declaration order, using ordinary put for duplicates and destination growth.
     * An expanded source may have lost or reordered keys through a live view.
     */
    override fun putAll(from: Map<out String, Any?>) {
        if (from === this) return
        if (from !is CompactEntitySnapshot) return super.putAll(from)
        val slots = from.compact ?: return super.putAll(from)
        // Read only the populated prefix, even when capacity exceeds the export.
        val end = from.used
        var offset = 0
        while (offset < end) {
            put(slots[offset] as String, slots[offset + 1])
            offset += 2
        }
    }

    /**
     * Concurrent read-only callers may request views simultaneously. Publish a
     * complete map once and keep the original slots intact for in-flight readers.
     */
    private fun fullMap(): LinkedHashMap<String, Any?> = expanded ?: synchronized(this) {
        expanded ?: LinkedHashMap<String, Any?>(maxOf(SMALL_ROW_SLOTS, used)).also { map ->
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

    /** ObjectOutputStream invokes this hook reflectively. Only the ordered map goes on the wire. */
    fun writeReplace(): Any = fullMap()

    private companion object {
        private const val serialVersionUID: Long = 1L
    }
}

private const val SMALL_CAPACITY_LIMIT = 6
private const val INDEXED_CAPACITY_LIMIT = 43
private const val LOAD_FACTOR_NUMERATOR = 3
private const val LOAD_FACTOR_DENOMINATOR = 4
private const val SMALL_ROW_SLOTS = 8
private const val MAX_ROW_SLOTS = 64
