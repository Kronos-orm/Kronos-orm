package com.kotlinorm.utils

import com.kotlinorm.Kronos
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.utils.DataSourceUtil.orDefault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class DataSourceUtilTest {
    private val source: KronosDataSourceWrapper? = null
    private val first = object : KronosDataSourceWrapper by NoneDataSourceWrapper {
        override fun invoke(): KronosDataSourceWrapper = error("Fixed lookup must not invoke the wrapper")
    }
    private val second = object : KronosDataSourceWrapper by NoneDataSourceWrapper {}

    /** Both public calls and internal lookups must preserve the registered decorator. */
    @Test
    fun fixedBindingRetainsDecorator() = withRestoredSource {
        Kronos.dataSource = first
        val saved = Kronos.dataSource
        assertSame(first, source.orDefault())
        assertSame(first, Kronos.dataSource())
        Kronos.dataSource = second
        assertSame(second, Kronos.dataSource())
        Kronos.dataSource = saved
        assertSame(first, source.orDefault())
    }

    /**
     * A tenant route is lazy and each resolution may return a different instance.
     * Explicit arguments and later fixed registrations must bypass the route entirely.
     */
    @Test
    fun switchingModesNeverCachesATenant() = withRestoredSource {
        var calls = 0
        Kronos.dataSource = first
        Kronos.dataSource = { if (++calls == 1) first else second }
        // Neither registration nor a caller-supplied wrapper resolves the route.
        assertSame(second, second.orDefault())
        assertEquals(0, calls)
        assertSame(first, source.orDefault())
        assertSame(second, source.orDefault())
        Kronos.dataSource = first
        assertSame(first, source.orDefault())
        assertEquals(2, calls)
    }

    private fun withRestoredSource(block: () -> Unit) {
        val previous = Kronos.dataSource
        try {
            block()
        } finally {
            Kronos.dataSource = previous
        }
    }
}
