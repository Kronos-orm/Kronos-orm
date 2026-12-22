package com.kotlinorm.beans.parser

import com.kotlinorm.beans.parser.NamedParameterUtils.parseSqlStatement
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.cache.namedSqlCache
import com.kotlinorm.exceptions.InvalidDataAccessApiUsageException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class NamedParameterCacheTest {
    /** Bind each map on first access, even when the initial parse populated the shared cache. */
    @Test
    fun scalarRowsOwnTheirLazyValues() {
        val sql = "INSERT INTO cache_values VALUES (:p, :p, :q)"
        val values = mutableMapOf<String, Any?>("p" to 1)
        val first = parseSqlStatement(sql, values)
        val second = parseSqlStatement(sql, mapOf("p" to 3, "q" to "x"))
        assertTrue(namedSqlCache[sql]!!.paramMap.isEmpty())

        // Mutations before first access are visible, later ones cannot rewrite a bound array.
        values["p"] = 2
        assertEquals(listOf<Any?>(2, 2, null), first.jdbcParamList.toList())
        values["p"] = 4
        assertEquals(listOf<Any?>(2, 2, null), first.jdbcParamList.toList())
        assertEquals(listOf<Any?>(3, 3, "x"), second.jdbcParamList.toList())
        assertNotSame(first.jdbcParamList, second.jdbcParamList)
    }

    /**
     * The mutable public API permits changing both names and individual offset pairs.
     * A path assigned after parsing must invalidate the simple-name shortcut for that row.
     */
    @Test
    fun editedNamesAndRangesStayLocal() {
        val sql = "select :value from editable_metadata"
        val first = parseSqlStatement(sql, mapOf("row" to mapOf("id" to 7)))
        first.parameterNames[0] = "row.id"
        first.parameterIndexes[0][0] = 0
        assertEquals(listOf("row.id"), first.jdbcParameterNames)
        assertEquals(listOf<Any?>(7), first.jdbcParamList.toList())

        val second = parseSqlStatement(sql, mapOf("value" to 9))
        assertEquals(listOf("value"), second.jdbcParameterNames)
        assertEquals(listOf<Any?>(9), second.jdbcParamList.toList())
        assertEquals(7, second.parameterIndexes[0][0])
        assertEquals("select ? from editable_metadata", second.jdbcSql)
    }

    /** A normalized SQL string can have different offsets from the original cache key. */
    @Test
    fun escapedColonsUseNormalizedOffsetsAcrossScalarAndListExecutions() {
        val sql = "select \\:literal where id in (:ids)"
        val values = mapOf("ids" to listOf(1, 2))
        assertEquals("select :literal where id in (?)", parseSqlStatement(sql, values).jdbcSql)
        val expanded = parseSqlStatement(sql, values, setOf(0))
        assertEquals("select :literal where id in (?, ?)", expanded.jdbcSql)
        assertEquals(listOf("ids", "ids"), expanded.jdbcParameterNames)
        val scalar = parseSqlStatement(sql, values)
        assertEquals("select :literal where id in (?)", scalar.jdbcSql)
        assertEquals(values["ids"], scalar.jdbcParamList.single())
    }

    /** Preserve the ordering of repeated occurrences when the second one expands per batch row. */
    @Test
    fun batchBindingsKeepVariableWidths() {
        val task = KronosAtomicBatchTask(
            "update cache_batch set data = :ids where id in (:ids)",
            arrayOf(mapOf("ids" to listOf(1)), mapOf("ids" to listOf(2, 3))),
            listParameterOccurrences = setOf(1)
        )
        val rows = task.parsedSqlArr()
        assertEquals("update cache_batch set data = ? where id in (?)", rows[0].jdbcSql)
        assertEquals("update cache_batch set data = ? where id in (?, ?)", rows[1].jdbcSql)
        assertEquals(listOf<Any?>(listOf(1), 1), rows[0].jdbcParamList.toList())
        assertEquals(listOf<Any?>(listOf(2, 3), 2, 3), rows[1].jdbcParamList.toList())
        assertEquals(listOf("ids", "ids", "ids"), rows[1].jdbcParameterNames)
    }

    @Test
    fun placeholderValidationRemainsLazyOnRepeatedExecutions() {
        repeat(2) {
            val row = parseSqlStatement("select :id, ? from mixed_cache")
            assertEquals("select ?, ? from mixed_cache", row.jdbcSql)
            assertFailsWith<InvalidDataAccessApiUsageException> { row.jdbcParamList }
            assertFailsWith<InvalidDataAccessApiUsageException> { row.jdbcParameterNames }
        }
    }

    /** Cached metadata can be inspected and edited publicly without rewriting the lexical plan. */
    @Test
    fun publicCacheViewCannotRewriteBindings() {
        val sql = "select :a from exposed_cache"
        parseSqlStatement(sql)
        val view = namedSqlCache[sql]!!
        view.parameterNames[0] = "other"
        view.parameterIndexes[0][0] = 0
        view.unnamedParameterCount = 1
        val result = parseSqlStatement(sql, mapOf("a" to 4))
        assertEquals("select ? from exposed_cache", result.jdbcSql)
        assertEquals(listOf("a"), result.jdbcParameterNames)
        assertEquals(4, result.jdbcParamList.single())
    }

    @Test
    fun aBoundRowUsedAsACacheSeedCannotSubstituteADifferentStatement() {
        val seed = parseSqlStatement("select :id from old_table")
        seed.parameterNames[0] = "replacement"
        val sql = "select :id from new_table"
        namedSqlCache[sql] = seed
        val row = parseSqlStatement(sql, mapOf("replacement" to 8))
        assertEquals("select ? from new_table", row.jdbcSql)
        assertEquals(8, row.jdbcParamList.single())
    }

    /** Manually supplied metadata is copied once before binding every row in the batch. */
    @Test
    fun manuallySeededBatchOwnsItsMetadata() {
        val sql = "select :v from seeded_cache"
        val seed = ParsedSql(sql).apply { addNamedParameter("alias", 7, 9) }
        namedSqlCache[sql] = seed
        val task = KronosAtomicBatchTask(sql, arrayOf(mapOf("alias" to 1), mapOf("alias" to 2)))
        val (first, second) = task.parsedSqlArr()
        seed.parameterNames.clear()
        first.parameterNames[0] = "missing"
        assertEquals(null, first.jdbcParamList.single())
        assertEquals(2, second.jdbcParamList.single())
        assertEquals(listOf("alias"), second.jdbcParameterNames)
    }

    /**
     * Concurrent requests may race on the first cache miss. Each request can edit its row
     * without changing the lexical plan or another thread's names, offsets or values.
     */
    @Test
    fun concurrentBindingsOwnRows() {
        val sql = "select :id from concurrent_bindings"
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 24).map { id ->
                executor.submit<Int> {
                    start.await()
                    val row = parseSqlStatement(sql, mapOf("id" to id))
                    row.parameterNames[0] = "unused"
                    row.parameterIndexes[0][0] = 0
                    val next = parseSqlStatement(sql, mapOf("id" to id))
                    assertEquals(7, next.parameterIndexes[0][0])
                    next.jdbcParamList.single() as Int
                }
            }
            start.countDown()
            assertEquals((0 until 24).toList(), futures.map { it.get() })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun emptyBatchDoesNotParseInvalidSql() {
        val task = KronosAtomicBatchTask("select :{unfinished", emptyArray())
        assertTrue(task.parsedSqlArr().isEmpty())
        assertEquals(null, task.parsedArr().first)
    }
}
