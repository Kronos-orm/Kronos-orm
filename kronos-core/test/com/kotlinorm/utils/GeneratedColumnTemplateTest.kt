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

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.interfaces.NamingStrategy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GeneratedColumnTemplateTest {
    private fun field(name: String) = Field(name, name, tableName = "TestRow")

    /**
     * The input list, the caller's Field and every returned list have distinct ownership.
     * A sublist must remain a backed view, including changes via a list iterator.
     */
    @Test
    fun mutationDoesNotLeakThroughTemplatesOrViews() {
        val seed = field("one")
        val inputs = mutableListOf(seed, field("two"))
        val template = GeneratedColumnTemplate(inputs, emptyArray(), false)
        seed.name = "changed"
        inputs.clear()
        val columns = template.newColumns()
        val other = template.newColumns()
        assertEquals(2, columns.size)
        assertEquals("one", columns.first().name)
        assertNotSame(other.first(), columns.first())
        assertEquals(other, columns)
        assertEquals(other.hashCode(), columns.hashCode())

        // Iterator mutation and direct writes must update the same backing list.
        val cursor = columns.listIterator()
        cursor.next().name = "edited"
        val added = field("three")
        cursor.add(added)
        assertSame(added, columns[1])
        cursor.previous()
        cursor.set(field("four"))
        assertEquals("four", columns[1].name)
        cursor.remove()
        columns.subList(1, 2).clear()
        assertEquals("edited", columns.single().name)
        columns.clear()
        assertTrue(columns.isEmpty())
        assertEquals("one", other.first().name)
        assertEquals(other, template.newColumns())
    }

    /**
     * Custom strategies can read and mutate state on each call. Check the
     * constructor's field-then-table order and the point where exceptions surface.
     */
    @Test
    fun customCallbacksAreEagerAndOrdered() {
        val names = arrayOf("one", "two")
        val template = GeneratedColumnTemplate(names.map(::field), names, true)
        val table = Kronos.tableNamingStrategy
        val field = Kronos.fieldNamingStrategy
        val calls = mutableListOf<String>()
        try {
            Kronos.tableNamingStrategy = strategy {
                calls.add(it)
                "t" + calls.size
            }
            Kronos.fieldNamingStrategy = strategy {
                calls.add(it)
                "f" + calls.size
            }
            val columns = template.newColumns()
            assertEquals(listOf("one", "TestRow", "two", "TestRow"), calls)
            assertEquals(listOf("f1", "f3"), columns.map { it.columnName })
            assertEquals(listOf("t2", "t4"), columns.map { it.tableName })

            // Merely creating another list must propagate the error before any read.
            Kronos.tableNamingStrategy = strategy { error("stop") }
            assertFailsWith<IllegalStateException> { template.newColumns() }
        } finally {
            Kronos.fieldNamingStrategy = field
            Kronos.tableNamingStrategy = table
        }
    }

    private fun strategy(convert: (String) -> String) = object : NamingStrategy {
        override fun k2db(name: String) = convert(name)
        override fun db2k(name: String) = name
    }
}
