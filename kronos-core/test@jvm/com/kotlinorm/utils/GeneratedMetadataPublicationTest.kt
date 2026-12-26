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

import com.kotlinorm.exceptions.ConflictingEnumMetadata
import com.kotlinorm.exceptions.ConflictingGeneratedKPojoFactory
import com.kotlinorm.exceptions.ConflictingGeneratedProvider
import com.kotlinorm.exceptions.UnsupportedType
import com.kotlinorm.interfaces.KPojo
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.reflect.KType
import kotlin.reflect.KTypeProjection
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GeneratedMetadataPublicationTest {
    class Row : KPojo
    private enum class State { NEW, SENT }

    private fun provider(name: String, register: GeneratedTypeRegistrar.() -> Unit) = object : GeneratedTypeProvider {
        override val id = name
        override fun contributeTo(registrar: GeneratedTypeRegistrar) = registrar.register()
    }

    /** Reusing the captured graph cannot expose the provider's registrar or mutable collections. */
    @Test
    fun capturedContributionsStayIsolatedAndEquivalentIdsKeepTheFirstFactory() {
        val type = typeOf<Row>()
        assertTrue(canReuseGeneratedRegistration(type))
        assertTrue(canReuseGeneratedRegistration(typeOf<State?>()))
        assertFalse(canReuseGeneratedRegistration(typeOf<List<Row>>()))
        val first = KPojoFactory { Row() }
        val names = mutableListOf("NEW", "SENT")
        val key = StaticTypeRef("sample", false)
        val ancestors = mutableListOf(StaticTypeRef("base", false))
        val info = StaticTypeInfo(key, ancestors)
        val registry = GeneratedTypeMetadataRegistry()
        lateinit var escaped: GeneratedTypeRegistrar
        var calls = 0
        registry.register(provider("same") {
            calls++
            escaped = this
            registerKPojo(type, "Row", "()", first)
            registerEnum(typeOf<State>(), names, EnumFactory { State.valueOf(it) })
            registerTypeInfo(info)
        })
        registry.register(provider("same") {
            calls++
            registerTypeInfo(info)
            registerEnum(typeOf<State?>(), names, EnumFactory { State.valueOf(it) })
            registerKPojo(typeOf<Row?>(), "Row", "()", KPojoFactory { error("duplicate") })
        })
        val late = StaticTypeRef("late", false)
        escaped.registerTypeInfo(StaticTypeInfo(late))
        names.clear()
        ancestors.clear()
        val snapshot = registry.snapshot()
        assertEquals(2, calls)
        assertSame(first, snapshot.kPojoFactory(type)?.factory)
        assertNull(snapshot.typeInfo(late))
        assertEquals(listOf("NEW", "SENT"), snapshot.enumMetadata(typeOf<State>())?.entryNames)
        assertEquals(listOf(StaticTypeRef("base", false)), snapshot.typeInfo(key)?.directSupertypes)
    }

    /** An initially empty user list may change before freeze. A failed attempt must not seal the registry. */
    @Test
    fun mutableTypesAreRevalidatedOnEveryFreezeAttempt() {
        val projections = mutableListOf<KTypeProjection>()
        val forwarding = object : KType by typeOf<Row>() {
            override val arguments: List<KTypeProjection> get() = projections
        }
        assertFalse(canReuseGeneratedRegistration(forwarding))
        val registry = GeneratedTypeMetadataRegistry()
        val factory = KPojoFactory { Row() }
        var calls = 0
        registry.register(provider("mutable") {
            calls++
            registerKPojo(forwarding, "Row", "()", factory)
        })
        projections += KTypeProjection.STAR
        assertFailsWith<UnsupportedType> { registry.freeze() }
        registry.register(provider("afterFailure") {})
        projections.clear()
        assertSame(factory, registry.snapshot().kPojoFactory(typeOf<Row>())?.factory)
        assertEquals(1, calls)
    }

    /** A duplicate provider mismatch takes precedence over merging independently named modules. */
    @Test
    fun cachedRegistrationPreservesConflictKinds() {
        fun rows(id: String, signature: String) = provider(id) {
            registerKPojo(typeOf<Row>(), "Row", signature, KPojoFactory { Row() })
        }
        val registry = GeneratedTypeMetadataRegistry()
        registry.register(rows("module", "first"))
        registry.register(rows("other", "different"))
        assertFailsWith<ConflictingGeneratedKPojoFactory> { registry.freeze() }
        registry.register(rows("module", "second"))
        assertFailsWith<ConflictingGeneratedProvider> { registry.freeze() }

        val states = GeneratedTypeMetadataRegistry()
        val names = listOf("NEW", "SENT")
        states.register(provider("one") { registerEnum(typeOf<State>(), names, EnumFactory { State.valueOf(it) }) })
        states.register(provider("two") {
            registerEnum(typeOf<State>(), names.reversed(), EnumFactory { State.valueOf(it) })
        })
        assertFailsWith<ConflictingEnumMetadata> { states.freeze() }
    }

    /** The callback can complete after a snapshot is published. Never append it to that graph. */
    @Test
    fun registrationRechecksTheBoundaryAfterCapture() {
        val registry = GeneratedTypeMetadataRegistry()
        val key = StaticTypeRef("late", false)
        assertFailsWith<IllegalStateException> {
            registry.register(provider("late") {
                registerTypeInfo(StaticTypeInfo(key))
                registry.freeze()
            })
        }
        assertNull(registry.snapshot().typeInfo(key))
    }

    /**
     * Race first lookup with explicit freeze, then exercise the lock-free path on
     * every worker. One graph must survive both repeated reads and rejected writes.
     */
    @Test
    fun readersObserveOneFrozenGraph() {
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        val registry = GeneratedTypeMetadataRegistry()
        val factory = KPojoFactory { Row() }
        registry.register(provider("readers") { registerKPojo(typeOf<Row>(), "Row", "()", factory) })
        try {
            val readers = List(4) { index ->
                pool.submit<GeneratedTypeMetadataSnapshot> {
                    barrier.await(10, TimeUnit.SECONDS)
                    if (index == 0) registry.freeze()
                    val first = registry.snapshot()
                    assertSame(factory, first.kPojoFactory(typeOf<Row>())?.factory)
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
