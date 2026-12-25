/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.Kronos
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class RoutedCard(val id: Int, val name: String)

/** Record which connector actually received the rendered query, including empty cursors. */
private class ReadRoute : SampleMysqlJdbcWrapper(), KronosRowMappingDataSourceWrapper {
    var executions = 0

    override fun toList(task: KAtomicQueryTask): List<Any?> {
        executions++
        return emptyList()
    }

    override fun first(task: KAtomicQueryTask): Any? {
        executions++
        return null
    }

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> {
        executions++
        return emptyList()
    }

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> {
        executions++
        return KronosRowFirstResult.Empty
    }
}

class QueryDataSourceResolutionTest : MysqlTestBase() {
    /**
     * Invoke the same terminal twice. Resolving during both build and execution would
     * route the first request to the second tenant. Storing the route on the builder
     * would send the second request to the first tenant.
     */
    private fun assertPerInvocation(read: () -> Unit) {
        val previous = Kronos.dataSource
        val first = ReadRoute()
        val second = ReadRoute()
        var resolutions = 0
        try {
            Kronos.dataSource = { if (++resolutions == 1) first else second }
            read()
            assertEquals(1, resolutions)
            assertEquals(1, first.executions)
            assertEquals(0, second.executions)
            read()
            assertEquals(2, resolutions)
            assertEquals(1, first.executions)
            assertEquals(1, second.executions)
        } finally {
            Kronos.dataSource = previous
        }
    }

    /** Cover raw, typed, entity, manually mapped and filtered terminals. */
    @Test
    fun selectReadsResolveOneConnectorEach() {
        val query = ReuseParent().select().cascade(false)
        assertPerInvocation { query.toMapList() }
        assertPerInvocation { query.toList() }
        assertPerInvocation { query.toList<ReuseParent>() }
        assertPerInvocation { query.toList { row -> row.rowNumber } }
        assertPerInvocation { query.firstOrNull() }
        assertPerInvocation { query.firstOrNull<ReuseParent>() }
        assertPerInvocation { query.firstOrNull { row -> row.rowNumber } }
        assertPerInvocation { assertFailsWith<NoSuchElementException> { query.first() } }
        val filtered = ReuseParent().where { it.id > 0 }
        assertPerInvocation { filtered.toList<ReuseParent>() }
    }

    /** Both constructor and plain projections must route JOIN and UNION children consistently. */
    @Test
    fun nestedReadShapesShareOneRoutePerExecution() {
        val single = ReuseParent().select { RoutedCard(it.id, it.name) }
        val joined = ReuseParent().join(ReuseChild()) { parent, child ->
            innerJoin { parent.id == child.parentId }.select { [parent.id, child.name] }
        }
        val cards = ReuseParent().join(ReuseChild()) { parent, child ->
            innerJoin { parent.id == child.parentId }.select { RoutedCard(parent.id, child.name) }
        }
        val combined = ReuseParent().select() unionAll ReuseParent().select()
        assertPerInvocation { single.toList() }
        assertPerInvocation { single.firstOrNull() }
        assertPerInvocation { joined.toMapList() }
        assertPerInvocation { joined.toMapOrNull() }
        assertPerInvocation { cards.toList() }
        assertPerInvocation { assertFailsWith<NoSuchElementException> { cards.first() } }
        assertPerInvocation { combined.toList<ReuseParent>() }
        assertPerInvocation { combined.toMapOrNull() }
    }

    /** Neither an explicit argument nor a context receiver may invoke the default provider. */
    @Test
    fun explicitAndContextRoutesBypassTheProvider() {
        val previous = Kronos.dataSource
        val route = ReadRoute()
        val query = ReuseParent().select().cascade(false)
        try {
            Kronos.dataSource = { error("Unexpected default route") }
            query.toMapList(route)
            with(route) { query.toMapList() }
            assertEquals(2, route.executions)
        } finally {
            Kronos.dataSource = previous
        }
    }
}
