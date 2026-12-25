/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.dsl

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.IdentityHashMap
import com.kotlinorm.utils.PlatformThreadLocal

/**
 * Runtime source-identity scope used by compiler-lowered DSL field access.
 *
 * The public methods are runtime plumbing for generated code; applications should
 * not call them directly.
 */
object SourceIdentityScope {
    private val frames = PlatformThreadLocal { ArrayList<Frame>(1) }

    /** A plain select captures one table without constructing and mapping an input list. */
    internal fun frame(source: KPojo): Frame =
        Frame(listOf(Source(source, source.__tableName, 0)))

    fun frame(sources: List<KPojo>): Frame =
        Frame(sources.mapIndexed { index, source -> Source(source, source.__tableName, index) })

    /** Compiled callbacks and query builders share the same stack, including nested queries. */
    fun <T> withFrame(frame: Frame, block: () -> T): T = withQueryFrame(frame, block)

    /**
     * Inline the scope around each clause's own code. A predicate followed by sorting
     * need not allocate two capturing callbacks or dispatch both through one call site.
     * Keep the stack operations out of line so only the try/finally surrounds each body.
     */
    internal inline fun <T> withQueryFrame(frame: Frame, block: () -> T): T {
        val stack = enter(frame)
        return try {
            block()
        } finally {
            leave(stack)
        }
    }

    /** Return the exact stack that owns the frame, avoiding a second thread-local lookup. */
    private fun enter(frame: Frame): ArrayList<Frame> = frames.get().also { it.add(frame) }

    /** Drop the source even after a failed callback. Only nested queries grow the root stack. */
    private fun leave(stack: ArrayList<Frame>) {
        stack.removeAt(stack.lastIndex)
        if (stack.size == 1) stack.trimToSize()
    }

    /**
     * Resolve a field by the identity of the row that supplied it. For a predicate
     * like inner.amount > outer.amount the inner read can happen before the outer
     * read reveals the correlation. Record both aliases at that point so planning
     * can rebind earlier fields without relying on another access to the inner row.
     */
    fun resolveTableName(receiver: Any?, declaredTableName: String): String {
        val source = receiver as? KPojo ?: return declaredTableName
        val stack = frames.get()
        if (stack.isEmpty()) return declaredTableName

        // A top-level single source cannot shadow an outer row. An alias assigned
        // by a previous correlated predicate must still qualify subsequent reads.
        if (stack.size == 1) {
            val root = stack[0]
            val single = root.singleSource
            if (single != null) {
                if (single.pojo !== source) return declaredTableName
                return root.existingAliasFor(source) ?: single.tableName.ifBlank { declaredTableName }
            }
        }

        val frameIndex = stack.indexOfLast { it.contains(source) }
        if (frameIndex < 0) return declaredTableName

        val frame = stack[frameIndex]
        val currentFrame = stack.last()
        val matched = frame.sourceOf(source) ?: return declaredTableName
        val physicalTableName = matched.tableName.ifBlank { declaredTableName }
        if (frame !== currentFrame && currentFrame.hasPhysicalTable(physicalTableName)) {
            val outerAlias = frame.aliasFor(source)
            // Self-joins already qualify every outer occurrence. The inner table
            // can keep its physical name when there is no unique outer occurrence.
            if (!frame.hasDuplicatePhysicalTable(physicalTableName)) {
                currentFrame.aliasSingleSource(physicalTableName, stack.parentAliases())
            }
            return outerAlias
        }

        // A previous correlation may also shadow a later sibling subquery.
        val shadowsParent = frame === currentFrame && stack.dropLast(1).any { parent ->
            parent.hasAliasForPhysicalTable(physicalTableName) &&
                !parent.hasDuplicatePhysicalTable(physicalTableName)
        }
        return when {
            shadowsParent -> frame.aliasFor(source, stack.parentAliases())
            frame.hasDuplicatePhysicalTable(physicalTableName) -> frame.aliasFor(source)
            else -> frame.existingAliasFor(source) ?: physicalTableName
        }
    }

    /** Avoid every visible outer alias when assigning a nested table name. */
    private fun List<Frame>.parentAliases(): Set<String> =
        dropLast(1).flatMap { it.allAliases() }.toSet()

    class Frame internal constructor(
        private val sources: List<Source>
    ) {
        internal val singleSource = sources.singleOrNull()
        private var assignedAliases: IdentityHashMap<KPojo, String>? = null
        private fun aliases(): IdentityHashMap<KPojo, String> =
            assignedAliases ?: IdentityHashMap<KPojo, String>().also { assignedAliases = it }

        private val sourceTableCounts = if (sources.size < 2) emptyMap() else {
            sources.groupingBy { it.tableName }.eachCount()
        }

        fun contains(source: KPojo): Boolean =
            sources.any { it.pojo === source }

        fun sourceOf(source: KPojo): Source? =
            sources.firstOrNull { it.pojo === source }

        fun hasPhysicalTable(tableName: String): Boolean =
            sources.any { it.tableName == tableName }

        fun hasDuplicatePhysicalTable(tableName: String): Boolean =
            (sourceTableCounts[tableName] ?: 0) > 1

        /** A unique inner table can be rebound by physical name, unlike a self-join. */
        internal fun aliasSingleSource(tableName: String, reservedAliases: Set<String>) {
            val source = sources.singleOrNull { it.tableName == tableName } ?: return
            aliasFor(source.pojo, reservedAliases)
        }

        /**
         * Allocate the identity map only when correlation or a self-join actually
         * needs it. Identity keys distinguish equal data-class rows, while the
         * source index keeps aliases stable when a later sibling is visited first.
         */
        fun aliasFor(source: KPojo, reservedAliases: Set<String> = emptySet()): String {
            val aliases = aliases()
            return aliases.getOrPut(source) {
                val sourceInfo = sourceOf(source)
                val base = sourceInfo?.tableName?.takeIf { it.isNotBlank() } ?: source.__tableName
                var index = sourceInfo?.index ?: aliases.size
                var alias: String
                do {
                    alias = "${base}__k${index + 1}"
                    index++
                } while (alias in reservedAliases)
                alias
            }
        }

        fun aliasForSource(source: KPojo): String? {
            val sourceInfo = sourceOf(source) ?: return null
            return if (hasDuplicatePhysicalTable(sourceInfo.tableName) || existingAliasFor(source) != null) {
                aliasFor(source)
            } else {
                null
            }
        }

        fun existingAliasFor(source: KPojo): String? =
            assignedAliases?.get(source)

        fun hasAliasForPhysicalTable(tableName: String): Boolean =
            sources.any { source -> source.tableName == tableName && existingAliasFor(source.pojo) != null }

        fun allAliases(): Collection<String> =
            aliases().values

        fun aliasesByTableName(): Map<String, String> =
            sources.mapNotNull { source ->
                if (hasDuplicatePhysicalTable(source.tableName)) {
                    null
                } else {
                    existingAliasFor(source.pojo)?.let { alias -> source.tableName to alias }
                }
            }.toMap()
    }

    class Source internal constructor(
        val pojo: KPojo,
        val tableName: String,
        val index: Int
    )
}
