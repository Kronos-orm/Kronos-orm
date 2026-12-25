/**
 * Copyright 2022-2025 kronos-orm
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

import kotlin.concurrent.Volatile
import kotlin.reflect.KClass

class LRUCache<T, R>(
    private val capacity: Int = DEFAULT_LRU_CACHE_CAPACITY,
    private val keySelector: (T) -> Any? = { it },
    val defaultValue: ((T) -> R?)? = null
) {

    private val lock = RuntimeReentrantLock()
    private val map = hashMapOf<Any?, Node<R>>()
    private val head: Node<R> = Node()
    private val tail: Node<R> = Node()

    init {
        head.next = tail
        tail.prev = head
    }

    operator fun get(key: T): R? = lock.withLock { lookup(key, keySelector(key)) }

    // Publish only immutable class and SQL keys. Readers may inspect the immutable key/value pair,
    // never the links. An absent entry and a cached null must stay distinguishable.
    @Volatile private var recentNode: Node<R>? = null

    /**
     * SQL text uses value equality. Class metadata requires the same class identity.
     * The most recent node is already at the tail, so reading it changes no LRU state.
     * A volatile read orders this hit before any concurrent invalidation. All mutations
     * invalidate the reference before relinking, including promotions by ordinary get().
     * Misses, loaders and any key that could run custom equality retain normal locking.
     */
    internal fun getByCacheKey(key: T, cacheKey: Any?): R? {
        val recent = recentNode
        if (recent != null && recent.matches(cacheKey)) return recent.value
        return lock.withLock {
            val value = lookup(key, cacheKey)
            // Check the actual tail after a potentially reentrant loader or zero-capacity eviction.
            val last = tail.prev!!
            if (last.matches(cacheKey)) recentNode = last
            value
        }
    }

    /** Avoid a volatile write on every mutation in caches that never publish nodes. */
    private fun invalidateRecentNode() {
        if (recentNode != null) recentNode = null
    }

    /**
     * Called under the reentrant lock. A node with a null value is still a hit.
     * Run the loader under the same lock so concurrent misses cannot initialize twice.
     */
    private fun lookup(key: T, cacheKey: Any?): R? {
        map[cacheKey]?.let { node ->
            promote(node)
            return node.value
        }
        val loader = defaultValue ?: return null
        val value = loader(key)
        put(cacheKey, value)
        return value
    }

    /**
     * Use the caller's loader only for a missing node. It must provide a non-null value
     * before insertion. An existing nullable entry retains the cache's declared type.
     */
    @Suppress("UNCHECKED_CAST")
    operator fun get(key: T, defaultValue: ((T) -> R?)): R {
        return lock.withLock {
            val cacheKey = keySelector(key)
            map[cacheKey]?.let { node ->
                promote(node)
                return@withLock node.value as R
            }

            val value = defaultValue(key) ?: error("default value not found")
            put(cacheKey, value)
            value
        }
    }

    operator fun set(key: T, value: R) {
        lock.withLock {
            put(keySelector(key), value)
        }
    }

    /** Replace the old node before enforcing capacity. Only the selected key is retained. */
    private fun put(cacheKey: Any?, value: R?) {
        map.remove(cacheKey)?.let(::remove)
        val node = Node(cacheKey, value)
        addAtEnd(node)
        map[cacheKey] = node
        if (map.size > capacity) {
            val first = head.next!!
            remove(first)
            map.remove(first.cacheKey)
        }
    }

    private fun promote(node: Node<R>) {
        // Repeated lookups of the same statement already have the desired order.
        if (node.next === tail) return
        remove(node)
        addAtEnd(node)
    }

    private fun remove(node: Node<R>) {
        invalidateRecentNode()
        val next = node.next!!
        val prev = node.prev!!
        prev.next = next
        next.prev = prev
    }

    private fun addAtEnd(node: Node<R>) {
        invalidateRecentNode()
        val prev = tail.prev!!
        prev.next = node
        node.prev = prev
        node.next = tail
        tail.prev = node
    }

    private class Node<R>(
        val cacheKey: Any? = null,
        val value: R? = null
    ) {
        /** Only final String equality is safe here. A custom key may mutate or re-enter the cache. */
        fun matches(key: Any?): Boolean = when (key) {
            is String -> key == cacheKey
            is KClass<*> -> key === cacheKey
            else -> false
        }

        var next: Node<R>? = null
        var prev: Node<R>? = null
    }

    companion object {
        const val DEFAULT_LRU_CACHE_CAPACITY = 128
    }
}
