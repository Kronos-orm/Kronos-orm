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
    private val frames = PlatformThreadLocal { ScopeStack() }

    /**
     * The outer query only needs a reference. Correlated queries also need the
     * ordered path, including the root, to allocate non-shadowing aliases.
     * Release that path on unwind so pool threads retain no rows or large arrays.
     */
    internal class ScopeStack {
        var root: Frame? = null
        var path: ArrayList<Frame>? = null

        fun push(frame: Frame) {
            val outer = root
            if (outer == null) {
                root = frame
                return
            }
            val active = path ?: ArrayList<Frame>(2).also {
                it.add(outer)
                path = it
            }
            active.add(frame)
        }

        fun pop() {
            val active = path
            when {
                active == null -> root = null
                active.size == 2 -> path = null
                else -> active.removeAt(active.lastIndex)
            }
        }
    }

    /** A plain select captures one table without constructing and mapping an input list. */
    internal fun frame(source: KPojo): Frame =
        Frame(Source(source, source.__tableName, 0))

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
    private fun enter(frame: Frame): ScopeStack = frames.get().also { it.push(frame) }

    /** Keep stack internals outside the bytecode copied into a clause. */
    private fun leave(stack: ScopeStack) = stack.pop()

    /**
     * Resolve a field by the identity of the row that supplied it. For a predicate
     * like inner.amount > outer.amount the inner read can happen before the outer
     * read reveals the correlation. Record both aliases at that point so planning
     * can rebind earlier fields without relying on another access to the inner row.
     */
    fun resolveTableName(receiver: Any?, declaredTableName: String): String {
        val source = receiver as? KPojo ?: return declaredTableName
        val stack = frames.get()
        val root = stack.root ?: return declaredTableName

        // A top-level JOIN cannot shadow an outer row. A self-join still needs its
        // occurrence alias, and an earlier nested predicate may already have assigned one.
        val path = stack.path ?: return root.topLevelName(source, declaredTableName)
        return resolveNestedName(path, source, declaredTableName)
    }

    /** Lookup by row identity before consulting the physical name, including for blank names. */
    private fun Frame.topLevelName(source: KPojo, declared: String): String {
        val single = singleSource
        if (single != null) {
            if (single.pojo !== source) return declared
            return existingAliasFor(source) ?: single.tableName.ifBlank { declared }
        }
        val physical = sourceOf(source)?.tableName?.ifBlank { declared } ?: return declared
        return if (hasDuplicatePhysicalTable(physical)) aliasFor(source) else existingAliasFor(source) ?: physical
    }

    /**
     * Resolve against the innermost matching frame. A child can refer to an outer row
     * even after its own columns have been captured. Reserve both names in that case.
     */
    private fun resolveNestedName(stack: List<Frame>, source: KPojo, declaredTableName: String): String {
        var index = stack.lastIndex
        var matched = stack[index].sourceOf(source)
        while (matched == null && index > 0) matched = stack[--index].sourceOf(source)
        val physicalTableName = matched?.tableName?.ifBlank { declaredTableName } ?: return declaredTableName
        val frame = stack[index]
        val currentFrame = stack.last()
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
        val shadowsParent = frame === currentFrame && (0 until stack.lastIndex).any { position ->
            val parent = stack[position]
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
    private fun List<Frame>.parentAliases(): Set<String> = buildSet {
        for (index in 0 until this@parentAliases.lastIndex) addAll(this@parentAliases[index].allAliases())
    }

    class Frame private constructor(
        internal val singleSource: Source?,
        private val joined: List<Source>
    ) {
        internal constructor(sources: List<Source>) : this(sources.singleOrNull(), sources)
        internal constructor(source: Source) : this(source, emptyList())

        // Only correlation and alias enumeration need a list for a plain select.
        private val sources: List<Source>
            get() = if (singleSource != null && joined.isEmpty()) listOf(singleSource) else joined

        private var assignedAliases: IdentityHashMap<KPojo, String>? = null
        private fun aliases(): IdentityHashMap<KPojo, String> =
            assignedAliases ?: IdentityHashMap<KPojo, String>().also { assignedAliases = it }

        // A two-source frame has at most one duplicated name. Build a count index only
        // for wider joins, where repeated lookups would otherwise scan the whole tree.
        private val duplicatePair = if (joined.size == 2 && joined[0].tableName == joined[1].tableName) {
            joined[0].tableName
        } else null
        private val sourceTableCounts = if (joined.size > 2) joined.groupingBy { it.tableName }.eachCount() else null

        fun contains(source: KPojo): Boolean = sourceOf(source) != null

        /** The first matching occurrence owns the alias index, even for a repeated reference. */
        fun sourceOf(source: KPojo): Source? {
            singleSource?.let { return if (it.pojo === source) it else null }
            for (index in joined.indices) {
                val candidate = joined[index]
                if (candidate.pojo === source) return candidate
            }
            return null
        }

        fun hasPhysicalTable(tableName: String): Boolean =
            singleSource?.let { it.tableName == tableName } ?: joined.any { it.tableName == tableName }

        fun hasDuplicatePhysicalTable(tableName: String): Boolean =
            duplicatePair == tableName || (sourceTableCounts?.get(tableName) ?: 0) > 1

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
            assignedAliases != null && sources.any { source -> source.tableName == tableName && existingAliasFor(source.pojo) != null }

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
