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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeneratedEntityMapTest {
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
