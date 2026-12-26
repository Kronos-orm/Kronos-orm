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

import com.kotlinorm.beans.dsl.Field
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class GeneratedColumnConcurrencyTest {
    /**
     * Access a column out of order, then rename an earlier one to shadow it.
     * The initial descriptor must survive both indexed promotion and a full
     * list view without sharing the mutation with a different entity.
     */
    @Test
    fun firstDescriptorSurvivesPromotionAndNameChanges() {
        val template = GeneratedColumnTemplate(
            listOf(Field("a", "a"), Field("b", "b"), Field("c", "c")), emptyArray(), false
        )
        val fields = template.newColumns()
        val last = fields.firstColumnNamed("c")
        assertSame(last, fields.firstColumnNamed("c"))
        val first = fields[0]
        first.name = "c"
        assertSame(first, fields.firstColumnNamed("c"))
        val middleBeforeView = fields[1]
        assertSame(middleBeforeView, fields.firstColumnNamed("b"))
        assertSame(last, fields.toList().last())
        assertSame(first, fields[0])
        val separate = template.newColumns()
        val middle = separate[1]
        assertSame(middle, separate.listIterator(1).next())
        assertEquals("a", separate[0].name)
    }

    /** A scalar-only row needs no relation factories. */
    @Test
    fun concurrentReadersAgreeOnFieldIdentity() {
        val template = GeneratedColumnTemplate(listOf(Field("value", "value"), Field("id", "id")), emptyArray(), false)
        raceReaders("id") { template.newColumns() }
    }

    /** Even a losing relation candidate must be resolved outside the publication monitor. */
    @Test
    fun relationReadersAgreeOnTypeAndIdentity() {
        val template = GeneratedColumnTemplate(
            listOf(Field("value", "value"), Field("items", "items", isColumn = false)), emptyArray(), false
        )
        raceReaders("items") {
            lateinit var columns: MutableList<Field>
            columns = template.newColumnsFromRelations(GeneratedRelationTypes({
                assertFalse(Thread.holdsLock(columns))
                typeOf<List<Long?>>()
            }))
            columns
        }
    }

    /**
     * Readers racing on the first access must receive the same Field object.
     * Synchronize before each round so readers contend on a fresh, untouched row.
     */
    private fun raceReaders(name: String, row: () -> MutableList<Field>) {
        val readers = 4
        val executor = Executors.newFixedThreadPool(readers)
        try {
            repeat(20) {
                val columns = row()
                val barrier = CyclicBarrier(readers)
                val tasks = List(readers) { reader ->
                    executor.submit<Field> {
                        barrier.await(10, TimeUnit.SECONDS)
                        // Race slot publication against both kinds of full-list reads.
                        when (reader) {
                            0 -> columns.firstColumnNamed(name)
                            1 -> columns[1]
                            2 -> columns.listIterator(1).next()
                            else -> columns.iterator().asSequence().last()
                        }
                    }
                }
                // Join all workers before reading the published list on the main thread.
                val fields = tasks.map { it.get(15, TimeUnit.SECONDS) }
                assertEquals(name, columns.last().name)
                for (field in fields) assertSame(columns.last(), field)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
