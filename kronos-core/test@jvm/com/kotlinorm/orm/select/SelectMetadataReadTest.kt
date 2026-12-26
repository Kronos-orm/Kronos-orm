/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.annotations.Ignore
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.cache.kPojoDefaultSelectColumnsCache
import com.kotlinorm.cache.kPojoDefaultSelectFieldsCache
import com.kotlinorm.cache.kPojoInstanceCache
import com.kotlinorm.cache.kPojoLogicDeleteCache
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.resolveRuntimeMetadata
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Keep the cached metadata provider distinct from the query's exported instance. */
internal class SelectMetadataProbe : KPojo {
    @Ignore([IgnoreAction.ALL])
    val events = mutableListOf<String>()

    @Ignore([IgnoreAction.ALL])
    var failure: String? = null

    @Ignore([IgnoreAction.ALL])
    override var __kType = typeOf<SelectMetadataProbe>()

    @Ignore([IgnoreAction.ALL])
    override var __tableName = "select_metadata_probe"

    @Ignore([IgnoreAction.ALL])
    override var __columns = mutableListOf(
        Field("code", "code", tableName = __tableName, nullable = false),
        Field("removed", "removed", tableName = __tableName)
    )

    @Ignore([IgnoreAction.ALL])
    override var __tableIndexes: MutableList<KTableIndex> = mutableListOf(KTableIndex("uq_code", arrayOf("code"), "UNIQUE"))
        get() = field.also { read("indexes") }

    @Ignore([IgnoreAction.ALL])
    override var __createTime: KronosCommonStrategy = KronosCommonStrategy(false, Field("created"))
        get() = field.also { read("create") }

    @Ignore([IgnoreAction.ALL])
    override var __updateTime: KronosCommonStrategy = KronosCommonStrategy(false, Field("updated"))
        get() = field.also { read("update") }

    @Ignore([IgnoreAction.ALL])
    override var __logicDelete: KronosCommonStrategy = KronosCommonStrategy(true, Field("removed", "removed"))
        get() = field.also { read("delete") }

    @Ignore([IgnoreAction.ALL])
    override var __optimisticLock: KronosCommonStrategy = KronosCommonStrategy(false, Field("version"))
        get() = field.also { read("version") }

    override fun toDataMap() = mutableMapOf<String, Any?>().also { read("export") }

    private fun read(event: String) {
        events += event
        check(event != failure) { event }
    }
}

class SelectMetadataReadTest : MysqlTestBase() {
    /**
     * Even an unused strategy can fail during its first load. The next call must
     * retry only that load and its successors, then capture the current index list
     * and logical-delete rule before the instance exports its property values.
     */
    @Test
    fun coldFailuresAndHotReplacementsPreserveTheOriginalReadOrder() {
        val type = typeOf<SelectMetadataProbe>()
        val provider = SelectMetadataProbe()
        kPojoInstanceCache[type] = provider
        val row = SelectMetadataProbe()
        provider.events.clear()
        row.events.clear()
        provider.failure = "update"
        assertEquals("update", assertFailsWith<IllegalStateException> { row.select() }.message)
        assertEquals(listOf("indexes", "create", "update"), provider.events)
        assertTrue(row.events.isEmpty())

        provider.failure = null
        provider.events.clear()
        val original = row.select().context
        assertEquals(listOf("indexes", "update", "delete", "version"), provider.events)
        assertEquals(listOf("export"), row.events)
        assertEquals("removed", original.logicDeleteStrategy?.field?.name)

        // A second instance can supply different indexes even when the type key is identical.
        val replacement = SelectMetadataProbe().apply { __tableIndexes = mutableListOf() }
        kPojoInstanceCache[type] = replacement
        kPojoLogicDeleteCache[type] = null
        try {
            val next = row.select().context
            assertEquals(listOf("indexes"), replacement.events)
            assertNull(next.logicDeleteStrategy)
            assertTrue(listOf("code") in original.outputStableKeyCandidates())
            assertTrue(listOf("code") !in next.outputStableKeyCandidates())
            assertEquals("removed", original.logicDeleteStrategy?.field?.name)

            // The live index getter is observable on a warm lookup, even without pagination.
            replacement.failure = "indexes"
            assertEquals("indexes", assertFailsWith<IllegalStateException> { row.select() }.message)
            assertEquals(listOf("export", "export"), row.events)
        } finally {
            kPojoInstanceCache[type] = provider
            kPojoLogicDeleteCache[type] = original.logicDeleteStrategy
        }
    }

    /**
     * Only a bare runtime type may share its key with both default-selection caches.
     * A forwarding type must receive the same reads as the full metadata resolver
     * followed by the two independent projection lookups, even on hot entries.
     */
    @Test
    fun forwardingTypesRetainTheirIndividualCacheSelectors() {
        val type = typeOf<ReuseParent>()
        val reads = mutableListOf<String>()
        val forwarding = object : KType by type {
            override val classifier get() = type.classifier.also { reads += "classifier" }
            override val arguments get() = type.arguments.also { reads += "arguments" }
        }
        ReuseParent().select()
        val row = ReuseParent().apply { __kType = forwarding }
        reads.clear()
        val full = row.resolveRuntimeMetadata()
        val fields = kPojoDefaultSelectFieldsCache[forwarding]
        val columns = kPojoDefaultSelectColumnsCache[forwarding]
        val expected = reads.toList()
        assertTrue(expected.isNotEmpty())
        reads.clear()
        val context = row.select().context
        assertEquals(expected, reads)
        assertSame(full.allFields, context.allFields)
        assertSame(full.allColumns, context.allColumns)
        assertSame(fields, context.defaultSelectFields)
        assertSame(columns, context.defaultSelectColumns)
    }
}
