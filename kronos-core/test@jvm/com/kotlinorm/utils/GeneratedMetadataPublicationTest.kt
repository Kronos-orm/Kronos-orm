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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.utils

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class GeneratedMetadataPublicationTest {
    /**
     * Race first lookup with explicit freeze, then exercise the lock-free path on
     * every worker. One graph must survive both repeated reads and rejected writes.
     */
    @Test
    fun readersObserveOneFrozenGraph() {
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        val registry = GeneratedTypeMetadataRegistry()
        try {
            val readers = List(4) { index ->
                pool.submit<GeneratedTypeMetadataSnapshot> {
                    barrier.await(10, TimeUnit.SECONDS)
                    if (index == 0) registry.freeze()
                    val first = registry.snapshot()
                    repeat(100) { assertSame(first, registry.snapshot()) }
                    first
                }
            }
            // Joining with a deadline also detects recursive lock acquisition bugs.
            val graph = readers.first().get(15, TimeUnit.SECONDS)
            readers.forEach { assertSame(graph, it.get(15, TimeUnit.SECONDS)) }
            assertFailsWith<IllegalStateException> {
                registry.register(object : GeneratedTypeProvider {
                    override val id = "late"
                    override fun contributeTo(registrar: GeneratedTypeRegistrar) = Unit
                })
            }
            assertSame(graph, registry.snapshot())
        } finally {
            pool.shutdownNow()
        }
    }
}
