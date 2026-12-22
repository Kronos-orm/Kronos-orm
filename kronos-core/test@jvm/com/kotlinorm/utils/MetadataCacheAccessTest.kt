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
}
