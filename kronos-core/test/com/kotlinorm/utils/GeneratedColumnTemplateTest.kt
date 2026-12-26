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
import com.kotlinorm.beans.dsl.SourceIdentityScope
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

    /**
     * Re-enter descriptor lookup while a relation type is being resolved.
     * Both a sparse sibling and a fully indexed winner must retain their
     * identities without re-evaluating the factory that lost publication.
     */
    @Test
    fun reentrantRelationLookupReusesTheCandidate() {
        val fields = listOf(field("line"), field("label"), field("owner").copy(isColumn = false))
        val template = GeneratedColumnTemplate(fields, emptyArray(), false)
        for (siblings in 1..2) {
            var calls = 0
            lateinit var row: MutableList<Field>
            val captured = mutableListOf<Field>()
            row = template.newColumnsFromRelations(GeneratedRelationTypes({
                calls++
                repeat(siblings) { captured.add(row[it]) }
                typeOf<Row?>()
            }))
            val owner = row.firstColumnNamed("owner")
            assertEquals(1, calls)
            assertSame(owner, row[2])
            captured.forEachIndexed { index, value -> assertSame(value, row[index]) }
            assertSame(owner, row.toList().last())
            assertEquals(1, calls)
        }
    }

    /**
     * A failed inner query must restore the enclosing aliases, then remove
     * the root frame. Resolve the same row outside the callback to detect leaks.
     */
    @Test
    fun failedNestedScopesRestoreOnlyActiveSources() {
        val outer = CatalogRow("catalog")
        val inner = CatalogRow("catalog")
        val leaf = CatalogRow("catalog")
        val scope = SourceIdentityScope
        val root = scope.frame(outer)
        scope.withFrame(root) {
            assertEquals("catalog", scope.resolveTableName(outer, "missing"))
            assertFailsWith<IllegalStateException> {
                scope.withFrame(scope.frame(inner)) {
                    val alias = scope.resolveTableName(outer, "missing")
                    assertEquals("catalog__k1", alias)
                    scope.withFrame(scope.frame(leaf)) {
                        assertEquals(alias, scope.resolveTableName(outer, "missing"))
                        assertEquals("catalog__k3", scope.resolveTableName(leaf, "missing"))
                        error("end child query")
                    }
                }
            }
            assertEquals("catalog__k1", scope.resolveTableName(outer, "missing"))
            assertEquals("missing", scope.resolveTableName(inner, "missing"))
        }
        assertEquals("missing", scope.resolveTableName(outer, "missing"))
    }

    /** A sparse rename can expose the second occurrence or shadow an unmaterialized field. */
    @Test
    fun templateIndexRespectsLiveNamesAndDuplicateOrder() {
        val template = GeneratedColumnTemplate(
            listOf(field("id"), field("other"), field("id"), field("tail")), emptyArray(), false
        )
        val row = template.newColumns()
        val first = row.firstColumnNamed("id")
        assertSame(row[0], first)
        first.name = "tail"
        assertSame(first, row.firstColumnNamed("tail"))
        val second = row.firstColumnNamed("id")
        assertSame(row[2], second)
        second.name = "renamed"
        assertFailsWith<NoSuchElementException> { row.firstColumnNamed("id") }
        assertSame(second, row.firstColumnNamed("renamed"))
        first.name = "id"
        assertSame(first, row.firstColumnNamed("id"))
        assertSame(row[3], row.firstColumnNamed("tail"))
        val other = template.newColumns()
        assertFailsWith<NoSuchElementException> { other.firstColumnNamed("renamed") }
        assertSame(other[0], other.firstColumnNamed("id"))
    }


    /**
     * Generated lookup starts with a later duplicate. Mutations on either sparse
     * descriptor must change the winner without invalidating its SQL metadata.
     */
    @Test
    fun sparseLookupKeepsDeclarationOrderAndAllColumnAttributes() {
        val declared = field("code").copy(
            columnName = "db_code", length = 49, scale = 2, nullable = false,
            kType = typeOf<String>(), dateFormat = "yyyy", defaultValue = "default",
            serializable = true, kDoc = "business key"
        )
        val template = GeneratedColumnTemplate(listOf(declared, field("other"), field("code")), emptyArray(), false)
        val row = template.newColumns()
        val later = row[2]
        val first = row.firstColumnNamed("code")
        assertSame(first, row[0])
        assertNotSame(first, later)
        assertEquals("db_code", first.columnName)
        assertEquals(49, first.length)
        assertEquals(2, first.scale)
        assertEquals(false, first.nullable)
        assertEquals(typeOf<String>(), first.kType)
        assertEquals("yyyy", first.dateFormat)
        assertEquals("default", first.defaultValue)
        assertTrue(first.serializable)
        assertEquals("business key", first.kDoc)
        // Both now shadow an unrelated name. Restore one and check the
        // remaining alias before completing the row by accessing its last slot.
        later.name = "alias"
        first.name = "alias"
        assertSame(first, row.firstColumnNamed("alias"))
        first.name = "code"
        assertSame(later, row.firstColumnNamed("alias"))
        assertSame(row[1], row.firstColumnNamed("other"))
        assertSame(first, row.firstColumnNamed("code"))
    }

    private class Row(override var __columns: MutableList<Field>) : KPojo

    private class CatalogRow(override var __tableName: String) : KPojo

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
        val table = Kronos.naming.table
        val field = Kronos.naming.column
        val calls = mutableListOf<String>()
        try {
            Kronos.naming.table = strategy {
                calls.add(it)
                "t" + calls.size
            }
            Kronos.naming.column = strategy {
                calls.add(it)
                "f" + calls.size
            }
            val columns = template.newColumns()
            assertEquals(listOf("one", "TestRow", "two", "TestRow"), calls)
            assertEquals(listOf("f1", "f3"), columns.map { it.columnName })
            assertEquals(listOf("t2", "t4"), columns.map { it.tableName })

            // Merely creating another list must propagate the error before any read.
            Kronos.naming.table = strategy { error("stop") }
            assertFailsWith<IllegalStateException> { template.newColumns() }
        } finally {
            Kronos.naming.column = field
            Kronos.naming.table = table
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

    /**
     * Looking up a scalar by name must skip generic relations, including ones
     * that precede it. Full materialization reuses the published field and only
     * resolves missing types. A second row must run its own factories.
     */
    @Test
    fun relationTypesAreCreatedPerPublishedField() {
        val relation = field("children").copy(isColumn = false)
        val template = GeneratedColumnTemplate(
            listOf(relation, field("id"), relation.copy(name = "parent")), emptyArray(), false
        )
        var children = 0
        var parents = 0
        val factories = GeneratedRelationTypes(
            {
                children++
                typeOf<List<Row?>?>()
            },
            {
                parents++
                typeOf<Row?>()
            }
        )
        val first = template.newColumnsFromRelations(factories)
        val second = template.newColumnsFromRelations(factories)
        assertEquals(3, first.size)
        assertEquals("id", first.firstColumnNamed("id").name)
        assertEquals(0, children)
        assertEquals(0, parents)

        val parent = first[2]
        assertEquals(typeOf<Row?>(), parent.kType)
        assertEquals(1, parents)
        assertEquals(0, children)
        // Iteration upgrades partial storage without replacing an existing field.
        assertSame(parent, first.iterator().asSequence().last())
        assertEquals(1, parents)
        assertEquals(1, children)
        assertEquals(typeOf<Row?>(), second[0].elementKType)
        assertNotSame(first[0], second[0])
        assertEquals(2, children)
        assertEquals(1, parents)
        assertFailsWith<IllegalArgumentException> { template.newColumnsFromRelations(GeneratedRelationTypes()) }
    }

    /** A failing type factory leaves the field unpublished and permits a retry. */
    @Test
    fun failedRelationTypeDoesNotPublishAnIncompleteField() {
        val template = GeneratedColumnTemplate(listOf(field("rows").copy(isColumn = false)), emptyArray(), false)
        var attempts = 0
        val columns = template.newColumnsFromRelations(GeneratedRelationTypes({
            if (++attempts == 1) error("retry")
            typeOf<List<Row>>()
        }))
        assertFailsWith<IllegalStateException> { columns[0] }
        assertEquals(typeOf<List<Row>>(), columns[0].kType)
        assertSame(columns[0], columns.firstColumnNamed("rows"))
        assertEquals(2, attempts)
    }

    private fun strategy(convert: (String) -> String) = object : NamingStrategy {
        override fun k2db(name: String) = convert(name)
        override fun db2k(name: String) = name
    }
}
