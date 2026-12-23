/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.utils

import com.kotlinorm.cache.metadataCacheKey
import kotlin.concurrent.thread
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MetadataCacheAccessTest {
    private val first = typeOf<String>()
    private val firstKey = first.metadataCacheKey()

    /** A cached absence is a real entry. Loading its nullable alias must not invoke the factory again. */
    @Test
    fun nullableStrategyIsLoadedOnlyOnce() {
        var calls = 0
        val cache = LRUCache<KType, Int?>(2, KType::metadataCacheKey) {
            calls++
            null
        }
        assertNull(cache.getByCacheKey(first, firstKey))
        assertNull(cache.getByCacheKey(typeOf<String?>(), firstKey))
        assertEquals(1, calls)
    }

    /** After a replacement finishes, readers of either outer nullability must see the new node. */
    @Test
    fun replacementFromAnotherThreadIsVisible() {
        val cache = LRUCache<KType, Int>(2, KType::metadataCacheKey)
        cache[first] = 1
        assertEquals(1, cache.getByCacheKey(first, firstKey))
        thread { cache[typeOf<String?>()] = 2 }.join()
        assertEquals(2, cache.getByCacheKey(first, firstKey))
    }

    /** Interleave both access forms so the next eviction proves which entry was most recently used. */
    @Test
    fun ordinaryPromotionCanEvictThePreviousClass() {
        val cache = LRUCache<KType, Int>(2, KType::metadataCacheKey)
        val second = typeOf<Int>()
        cache[second] = 1
        cache[first] = 2
        assertEquals(2, cache.getByCacheKey(first, firstKey))
        assertEquals(1, cache[second])
        cache[typeOf<Boolean>()] = 3
        assertNull(cache.getByCacheKey(first, firstKey))
    }

    /** A zero-capacity cache must never publish the entry it just evicted. */
    @Test
    fun immediatelyEvictedMetadataCannotBecomeAHit() {
        var calls = 0
        val cache = LRUCache<KType, Int>(0, KType::metadataCacheKey) { ++calls }
        assertEquals(1, cache.getByCacheKey(first, firstKey))
        assertEquals(2, cache.getByCacheKey(first, firstKey))
    }

    /**
     * Writer and readers rendezvous twice per generation. Every reader must see the
     * replacement even after a nullable strategy or a promotion in a previous generation.
     * Compare results after joining so a failed assertion cannot strand the other workers.
     */
    @Test
    fun concurrentHitsObserveEveryCompletedReplacement() {
        val cache = LRUCache<KType, Int?>(2, KType::metadataCacheKey)
        val barrier = java.util.concurrent.CyclicBarrier(5)
        val observed = List(4) { mutableListOf<Int?>() }
        val expected = List(128) { if (it % 3 == 0) null else it }
        val workers = observed.map { answers ->
            thread {
                repeat(expected.size) {
                    barrier.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    answers.add(cache.getByCacheKey(first, firstKey))
                    answers.add(cache.getByCacheKey(first, firstKey))
                    barrier.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        for (value in expected) {
            // A different class forces normal LRU promotion on alternating reads.
            cache[first] = value
            cache[typeOf<Long>()] = -1
            barrier.await(30, java.util.concurrent.TimeUnit.SECONDS)
            barrier.await(30, java.util.concurrent.TimeUnit.SECONDS)
        }
        workers.forEach { it.join() }
        observed.forEach { assertEquals(expected.flatMap { listOf(it, it) }, it.toList()) }
    }
}
