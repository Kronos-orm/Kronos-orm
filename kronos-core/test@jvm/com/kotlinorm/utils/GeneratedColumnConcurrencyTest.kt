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
import kotlin.test.Test
import kotlin.test.assertSame

class GeneratedColumnConcurrencyTest {
    /**
     * Readers racing on the first access must receive the same Field object.
     * Synchronize before each round so readers contend on a fresh, untouched row.
     */
    @Test
    fun concurrentReadersAgreeOnFieldIdentity() {
        val readers = 4
        val executor = Executors.newFixedThreadPool(readers)
        val template = GeneratedColumnTemplate(listOf(Field("id", "id")), emptyArray(), false)
        try {
            repeat(20) {
                val columns = template.newColumns()
                val barrier = CyclicBarrier(readers)
                val tasks = List(readers) {
                    executor.submit<Field> {
                        barrier.await(10, TimeUnit.SECONDS)
                        columns.first()
                    }
                }
                // Join all workers before reading the published list on the main thread.
                val fields = tasks.map { it.get(15, TimeUnit.SECONDS) }
                for (field in fields) assertSame(columns.first(), field)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
