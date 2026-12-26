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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GeneratedEntityMapTest {
    /**
     * Use individual arguments like the FIR exporter. An array is one cell, and
     * an explicit null occupies a slot. Check positional reads both before and
     * after a caller mutates the map through an escaped entry view.
     */
    @Test
    fun packedExportOwnsItsSlotsAndPreservesValueIdentity() {
        val bytes = byteArrayOf(1, 2)
        fun export() = generatedEntitySnapshot(
            "id", 4, "name", "Ada", "bytes", bytes, "active", true, "note", null
        )
        val first = export()
        val second = export()
        val ordered = first as OrderedEntitySnapshot
        assertSame(bytes, ordered.valueAtOrByName(2, "bytes"))
        assertTrue("note" in first)
        assertNull(ordered.valueAtOrByName(4, "note"))
        val copy = first.copySourceValues()

        // A type-changing update must work while the compact array is still active.
        first["name"] = 42
        val entries = first.entries
        entries.first().setValue(5)
        first["tail"] = true
        assertEquals(listOf("id", "name", "bytes", "active", "note", "tail"), entries.map { it.key })
        assertEquals(5, ordered.valueAtOrByName(0, "id"))
        assertEquals(42, first["name"])
        for (original in listOf(second, copy)) {
            assertEquals(4, original["id"])
            assertEquals("Ada", original["name"])
            assertSame(bytes, original["bytes"])
            assertFalse("tail" in original)
        }
    }

    /** Every array passed to the direct factory must contain complete key/value pairs. */
    @Test
    fun packedExportRejectsAnIncompleteRow() {
        assertFailsWith<IllegalArgumentException> {
            generatedEntitySnapshot("a", 1, "b", 2, "c", 3, "d", 4, "e", 5, "f")
        }
    }

    /** The final slot must remain addressable at the largest packed size. */
    @Test
    fun packedExportRetainsAllThirtyTwoEntries() {
        val cells = Array<Any?>(64) { index -> if (index % 2 == 0) "p${index / 2}" else index / 2 }
        val row = generatedEntitySnapshot(*cells)
        val ordered = row as OrderedEntitySnapshot
        assertEquals(31, ordered.valueAtOrByName(31, "p31"))
        assertEquals(31, row["p31"])
        assertEquals((0 until 32).toList(), row.values.toList())
    }

    /**
     * Repeated names overwrite in place even after the destination outgrows its
     * compact slots. Copy only the populated prefix and keep the source independent.
     */
    @Test
    fun mergingGeneratedRowsPreservesKeyOrderThroughGrowth() {
        val left = generatedEntityMap(4)
        left.putAll(mapOf("id" to 1, "name" to "old", "age" to 18))
        val right = generatedEntityMap(14)
        right["id"] = null
        right["amount"] = 10
        right["rate"] = 2
        right["age"] = 21
        right.putAll(right)

        // The first new key fills the destination and the second forces growth.
        left.putAll(right)
        right["rate"] = 3
        left.putAll(left)
        assertEquals(listOf("id", "name", "age", "amount", "rate"), left.keys.toList())
        assertEquals(listOf<Any?>(null, "old", 21, 10, 2), left.values.toList())
        assertEquals(3, right["rate"])
    }

    /** A removed key must not reappear when an expanded row is merged into a compact one. */
    @Test
    fun mergingExpandedRowsObservesRemovalsAndEntryUpdates() {
        val from = generatedEntityMap(4)
        from.putAll(mapOf("id" to 1, "amount" to 2))
        from.entries.first().setValue(5)
        from.keys.remove("amount")
        val to = generatedEntityMap(4)
        to["amount"] = 4
        to.putAll(from)
        assertEquals(listOf("amount", "id"), to.keys.toList())
        assertEquals(listOf<Any?>(4, 5), to.values.toList())
    }

    /**
     * First bind by ordinal and then mix ordinary writes with generated appends.
     * Lookups must see both the prefix and all subsequent keys. Copies taken on
     * either side of the first hash lookup own independent values and positions.
     */
    @Test
    fun wideSnapshotIndexesTheLivePrefixWhenNameLookupStarts() {
        val row = generatedEntityMap(23)
        repeat(8) { appendGeneratedEntityField(row, "p$it", it) }
        assertEquals(7, (row as OrderedEntitySnapshot).valueAtOrByName(7, "p7"))
        val before = row.copySourceValues()
        assertEquals(6, row["p6"])
        val after = row.copySourceValues()
        appendGeneratedEntityField(row, "p8", 8)
        row["p9"] = null
        assertEquals(8, row["p8"])
        assertTrue(row.containsKey("p9"))
        assertEquals(1, row.put("p1", 11))
        for (copy in listOf(before, after)) {
            assertEquals(1, copy["p1"])
            assertFalse(copy.containsKey("p8"))
            copy["other"] = 77
            assertFalse(row.containsKey("other"))
        }
    }

    /**
     * Exercise the largest compact snapshot with 32 distinct equal-hash keys. The
     * insertion order fast path and a reordered lookup must return the same values.
     * Once a view escapes, map edits override even the original ordinal.
     */
    @Test
    fun wideSnapshotHandlesHashCollisionsReorderingAndLiveViews() {
        val names = List(32) { key ->
            (0 until 5).joinToString("") { bit -> if (key and (1 shl bit) == 0) "Aa" else "BB" }
        }
        assertEquals(1, names.map { it.hashCode() }.distinct().size)
        val row = generatedEntityMap(43)
        val ordered = row as OrderedEntitySnapshot
        names.forEachIndexed { index, name -> appendGeneratedEntityField(row, name, index.takeUnless { it == 8 }) }
        val copy = row.copySourceValues()
        for ((index, name) in names.withIndex()) {
            val expected = index.takeUnless { it == 8 }
            assertEquals(expected, ordered.valueAtOrByName(index, name))
            assertEquals(expected, ordered.valueAtOrByName(31 - index, name))
            assertTrue(row.containsKey(name))
            assertEquals(expected, copy[name])
        }
        assertFalse(row.containsKey("missing"))
        assertEquals(31, row.put(names.last(), 42))
        assertEquals(31, copy[names.last()])
        row["extra"] = 99
        assertEquals(names + "extra", row.keys.toList())
        row.entries.first().setValue(51)
        assertEquals(51, ordered.valueAtOrByName(0, names.first()))
        assertEquals(0, copy[names.first()])
    }

    /** Concurrent readers may force view expansion without invalidating positional reads. */
    @Test
    fun wideSnapshotSupportsConcurrentReadOnlyViews() {
        val row = generatedEntityMap(24)
        repeat(18) { appendGeneratedEntityField(row, "field$it", it) }
        val ordered = row as OrderedEntitySnapshot
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val ready = java.util.concurrent.CyclicBarrier(4)
            val readers = List(4) { reader ->
                pool.submit<Int> {
                    ready.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    when (reader) {
                        0 -> row.entries.sumOf { it.value as Int }
                        1 -> row.copySourceValues().values.sumOf { it as Int }
                        else -> (0 until 18).sumOf { ordered.valueAtOrByName(17 - it, "field$it") as Int }
                    }
                }
            }
            for (reader in readers) assertEquals(153, reader.get(15, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * A mutation condition can replace values or expose a mutable entry view.
     * Later conditions must always see the entity's original snapshot, even after
     * the source or the copy switches from compact slots to an ordered map.
     */
    @Test
    fun conditionSnapshotsAreIndependentBeforeAndAfterIteration() {
        val row = generatedEntityMap(6)
        row["id"] = 13
        row["nullable"] = null
        val first = row.copySourceValues()
        first["id"] = 42
        first.entries.first().setValue(99)
        first.remove("nullable")
        // Taking a view of the copy may not materialize its contents into the source.
        assertEquals(13, row["id"])
        assertTrue(row.containsKey("nullable"))
        row.entries.first().setValue(22)
        val second = row.copySourceValues()
        row.clear()
        assertEquals(listOf("id", "nullable"), second.keys.toList())
        assertEquals(22, second["id"])
        assertEquals(99, first["id"])
        assertFalse(first.containsKey("nullable"))
    }

    /**
     * Reproduce the generated sequence, then mutate through the public map interface.
     * A present null still has a key, replacement returns the old value, and growing
     * beyond the compact layout keeps the original order and every mutation.
     */
    @Test
    fun distinctInitializationStillAllowsOrdinaryReplacements() {
        val row = generatedEntityMap(6)
        appendGeneratedEntityField(row, "id", 2)
        appendGeneratedEntityField(row, "child", null)
        appendGeneratedEntityField(row, "name", "first")
        appendGeneratedEntityField(row, "active", true)
        // No view has been requested. Both reads and replacement still use compact slots.
        assertTrue(row.containsKey("child"))
        assertEquals("first", row.put("name", "new"))
        assertEquals(4, row.size)
        row["extra"] = 9
        assertEquals(listOf("id", "child", "name", "active", "extra"), row.keys.toList())
        assertEquals("new", row["name"])
    }

    /**
     * A relationship key can be present with SQL NULL. Replacement must preserve
     * insertion order even when the next addition takes the map past four entries.
     */
    @Test
    fun snapshotGrowsWithoutChangingNullOrReplacementSemantics() {
        val row = generatedEntityMap(6)
        row["parent"] = null
        assertTrue(row.containsKey("parent"))
        assertFalse(row.containsKey("missing"))
        assertNull(row["parent"])
        for (id in 1..3) row["k$id"] = id
        assertEquals(2, row.put("k2", 9))
        row["last"] = 5
        assertEquals(listOf("parent", "k1", "k2", "k3", "last"), row.keys.toList())
        assertEquals(9, row["k2"])
    }

    /** Views must remain live when the caller edits the snapshot through any interface. */
    @Test
    fun entryViewAndIteratorMutationsAreVisibleToKeyLookups() {
        val row = generatedEntityMap(3)
        row["id"] = 1
        val entries = row.entries
        assertEquals(1, entries.first().setValue(2))
        assertEquals(2, row["id"])
        row["x"] = null
        assertEquals(2, entries.size)
        entries.iterator().apply { next(); remove() }
        assertFalse(row.containsKey("id"))
        row.clear()
        assertTrue(entries.isEmpty())
    }

    /** JVM serialization keeps a standard ordered map even for a one-field export. */
    @Test
    fun roundTripUsesOrdinaryLinkedMap() {
        val row = generatedEntityMap(2)
        row["id"] = 1
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(row) }
        val copy = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
        assertTrue(copy is LinkedHashMap<*, *>)
        assertEquals(1, copy["id"])
    }
}
