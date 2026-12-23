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
import com.kotlinorm.beans.dsl.KCascade
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.compiledInsertOutput
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.NamingStrategy
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GeneratedColumnTemplateTest {
    private fun field(name: String) = Field(name, name, tableName = "TestRow")

    private class Row(override var __columns: MutableList<Field>) : KPojo

    /**
     * Read out of order, rename an early field to shadow the last one, then
     * restore it. Both compiled entry points must observe live field names,
     * including the field identity previously returned by indexed access.
     */
    @Test
    fun compiledLookupRespectsInPlaceRenames() {
        val template = GeneratedColumnTemplate(listOf(field("one"), field("two"), field("three")), emptyArray(), false)
        val row = Row(template.newColumns())
        val last = compiledColumn(row, "three")
        val first = row.__columns[0]
        first.name = "three"
        first.columnName = "overridden"
        assertSame(first, compiledColumn(row, "three"))
        assertFailsWith<NoSuchElementException> { compiledColumn(row, "one") }
        first.name = "one"
        assertSame(last, compiledColumn(row, "three"))

        // INSERT SELECT binds an output copy, never the instance field itself.
        val output = compiledInsertOutput(row, "one")
        assertNotSame(first, output)
        assertEquals("one", output.columnName)
        assertEquals("", output.tableName)
        assertEquals("overridden", first.columnName)
        assertEquals("TestRow", first.tableName)
        assertEquals("one", template.newColumns()[0].columnName)
    }

    /**
     * Once an iterator or a write requests full storage, all earlier references
     * must survive. Subsequent lookups follow list order, including duplicates
     * introduced through backed views and an application-supplied replacement.
     */
    @Test
    fun compiledLookupTracksListEditsAndReplacement() {
        val template = GeneratedColumnTemplate(listOf(field("one"), field("two")), emptyArray(), false)
        val row = Row(template.newColumns())
        val previous = compiledColumn(row, "two")
        val columns = row.__columns
        val inserted = field("two")
        columns.add(0, inserted)
        assertSame(inserted, compiledColumn(row, "two"))
        assertSame(previous, columns[2])
        columns.subList(0, 2).clear()
        assertSame(previous, compiledColumn(row, "two"))
        columns[0] = inserted
        assertSame(inserted, compiledColumn(row, "two"))

        // Replacing the list makes the original template irrelevant to this owner.
        row.__columns = mutableListOf(previous)
        assertSame(previous, compiledColumn(row, "two"))
        assertFailsWith<NoSuchElementException> { compiledInsertOutput(row, "one") }
    }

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

    /**
     * A caller can mutate the seed arrays after template construction. A row can
     * also edit the published policy before another row resolves its first field.
     * Exercise both ownership boundaries and the partial-to-full publication path.
     */
    @Test
    fun relationPoliciesBelongToExactlyOneRow() {
        val policy = KCascade(
            properties = arrayOf("id"), targetProperties = arrayOf("ownerId"),
            defaultValue = arrayOf("0"), usage = arrayOf(KOperationType.SELECT)
        )
        val relation = field("children").copy(isColumn = false, cascade = policy)
        val template = GeneratedColumnTemplate(listOf(field("id"), relation), emptyArray(), false)
        policy.properties[0] = "seed"
        val first = template.newColumnsWithRelations(typeOf<List<Row?>?>())
        val second = template.newColumnsWithRelations(typeOf<List<Row?>?>())
        val published = checkNotNull(first[1].cascade)
        assertEquals("id", published.properties.single())
        published.properties[0] = "other"
        published.targetProperties[0] = "other"
        published.defaultValue[0] = "1"
        published.usage[0] = KOperationType.DELETE

        // Iterating must retain the exact instance returned before list materialization.
        assertSame(published, first.iterator().asSequence().last().cascade)
        val untouched = checkNotNull(second[1].cascade)
        assertEquals("id", untouched.properties.single())
        assertEquals("ownerId", untouched.targetProperties.single())
        assertEquals("0", untouched.defaultValue.single())
        assertEquals(KOperationType.SELECT, untouched.usage.single())
        assertEquals(typeOf<Row?>(), second[1].elementKType)
        assertFailsWith<IllegalArgumentException> { template.newColumnsWithRelations() }
    }

    private fun strategy(convert: (String) -> String) = object : NamingStrategy {
        override fun k2db(name: String) = convert(name)
        override fun db2k(name: String) = name
    }
}
