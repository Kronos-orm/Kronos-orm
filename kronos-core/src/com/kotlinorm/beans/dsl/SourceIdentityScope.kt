/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.dsl

import com.kotlinorm.utils.PlatformThreadLocal

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.IdentityHashMap

/**
 * Runtime source-identity scope used by compiler-lowered DSL field access.
 *
 * The public methods are runtime plumbing for generated code; applications should
 * not call them directly.
 */
object SourceIdentityScope {
    private val frames = PlatformThreadLocal { mutableListOf<Frame>() }

    fun frame(sources: List<KPojo>): Frame =
        Frame(sources.mapIndexed { index, source -> Source(source, source.__tableName, index) })

    fun <T> withFrame(frame: Frame, block: () -> T): T {
        val stack = frames.get()
        stack += frame
        return try {
            block()
        } finally {
            stack.removeAt(stack.lastIndex)
            if (stack.isEmpty()) {
                frames.remove()
            }
        }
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
        private val aliases = IdentityHashMap<KPojo, String>()
        private val sourceTableCounts = sources
            .groupingBy { it.tableName }
            .eachCount()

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

        fun aliasFor(source: KPojo, reservedAliases: Set<String> = emptySet()): String =
            aliases.getOrPut(source) {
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

        fun aliasForSource(source: KPojo): String? {
            val sourceInfo = sourceOf(source) ?: return null
            return if (hasDuplicatePhysicalTable(sourceInfo.tableName) || aliases.containsKey(source)) {
                aliasFor(source)
            } else {
                null
            }
        }

        fun existingAliasFor(source: KPojo): String? =
            aliases[source]

        fun hasAliasForPhysicalTable(tableName: String): Boolean =
            sources.any { source -> source.tableName == tableName && aliases.containsKey(source.pojo) }

        fun allAliases(): Collection<String> =
            aliases.values

        fun aliasesByTableName(): Map<String, String> =
            sources.mapNotNull { source ->
                if (hasDuplicatePhysicalTable(source.tableName)) {
                    null
                } else {
                    aliases[source.pojo]?.let { alias -> source.tableName to alias }
                }
            }.toMap()
    }

    class Source internal constructor(
        val pojo: KPojo,
        val tableName: String,
        val index: Int
    )
}
