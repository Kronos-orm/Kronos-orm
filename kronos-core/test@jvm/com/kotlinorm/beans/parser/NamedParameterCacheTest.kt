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
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
class NamedParameterCacheTest {
    /**
     * Reuse of an IN layout must not retain live values, share arrays or leak the previous width.
     * An empty parameter must still fail at parse time even after a successful cached expansion.
     */
    @Test
    fun repeatedListShapesRetainOnlySql() {
        val sql = "select id from list_cache where id in (:ids)"
        fun bind(values: List<Int?>) = parseSqlStatement(sql, mapOf("ids" to values), setOf(0))
        val input = mutableListOf<Int?>(1, null, 1)
        val first = bind(input)
        input[0] = 5
        assertEquals(listOf<Int?>(5, null, 1), first.jdbcParamList.toList())
        // Rebinding the same shape uses the new values but never mutates an older bound array.
        input[0] = 9
        val second = bind(input)
        assertEquals(5, first.jdbcParamList[0])
        assertEquals(9, second.jdbcParamList[0])
        assertEquals(List(3) { "ids" }, second.jdbcParameterNames)
        assertFailsWith<IndexOutOfBoundsException> { second.jdbcParameterNames[3] }
        for (size in listOf(1, 10, 100, 10, 100, 100, 256, 257, 2)) {
            val row = bind(List(size) { it })
            assertEquals(size, row.jdbcSql.count { it == '?' })
            assertEquals(size, row.jdbcParameterNames.size)
            assertEquals(List(size) { it }, row.jdbcParamList.toList())
        }
        assertFailsWith<InvalidDataAccessApiUsageException> { bind(emptyList()) }
    }

    /** Detached names and later width changes must bypass the cached typed-null hints. */
    @Test
    fun expandedNamesFollowTheBoundRow() {
        val sql = "select id from hint_cache where id in (:ids)"
        val input = mutableMapOf<String, Any?>("ids" to arrayOf("a", "b"), "other" to listOf(1, 2))
        val changed = parseSqlStatement(sql, input, setOf(0))
        changed.parameterNames[0] = "other"
        assertEquals(listOf("other", "other"), changed.jdbcParameterNames)
        assertEquals(listOf(1, 2), changed.jdbcParamList.toList())

        val row = parseSqlStatement(sql, input, setOf(0))
        val array = row.jdbcParamList
        array[0] = 3 // A JDBC array may contain values outside the input array's component type.
        assertEquals(listOf("a", "b"), (input["ids"] as Array<*>).toList())
        input["ids"] = intArrayOf(1, 2, 3)
        assertEquals(listOf("ids", "ids", "ids"), row.jdbcParameterNames)
    }

    /** SQL generation and null hints should obtain width without iterating the input. */
    @Test
    fun collectionWidthDoesNotConsumeElements() {
        var traversals = 0
        val source = object : AbstractCollection<Int>() {
            override val size = 100
            override fun iterator(): Iterator<Int> {
                traversals++
                return (1..size).iterator()
            }
        }
        val row = parseSqlStatement("select id from width_test where id in (:ids)", mapOf("ids" to source), setOf(0))
        assertEquals(100, row.jdbcSql.count { it == '?' })
        assertEquals(100, row.jdbcParameterNames.size)
        assertEquals(0, traversals)
        assertEquals((1..100).toList(), row.jdbcParamList.toList())
        assertEquals(1, traversals)
    }

    /** Non-collection sources can only be consumed once, including repeated list positions. */
    @Test
    fun nestedListExpansionOwnsSinglePassValues() {
        val sql = "select id where id in (:ids) and state = :state and other_id in (:ids)"
        for (start in listOf(0, 7)) {
            var reads = 0
            val ids = Iterable {
                check(++reads == 1)
                listOf(start, start + 1).iterator()
            }
            val row = parseSqlStatement(sql, mapOf("ids" to ids, "state" to "ready"), setOf(0, 2))
            assertEquals(listOf("ids", "ids", "state", "ids", "ids"), row.jdbcParameterNames)
            assertEquals(listOf(start, start + 1, "ready", start, start + 1), row.jdbcParamList.toList())
            assertEquals(1, reads)
        }
    }

    /** Primitive arrays are read lazily while bound JDBC arrays remain independent snapshots. */
    @Test
    fun primitiveArraysDoNotLeakAcrossWidths() {
        val sql = "select id from primitive_width where id in (:ids)"
        val ids = IntArray(100) { it }
        val first = parseSqlStatement(sql, mapOf("ids" to ids), setOf(0))
        ids[0] = 123
        assertEquals(123, first.jdbcParamList[0])
        ids[0] = 99
        val second = parseSqlStatement(sql, mapOf("ids" to longArrayOf(7, 9)), setOf(0))
        assertEquals(123, first.jdbcParamList[0])
        assertEquals(100, first.jdbcParameterNames.size)
        assertEquals(listOf(7L, 9L), second.jdbcParamList.toList())
        assertEquals(2, second.jdbcSql.count { it == '?' })
    }

    /**
     * Alternating two list widths keeps the total constant. The middle parameter must
     * still move with the first list, and a ByteArray can be both scalar and expanded.
     */
    @Test
    fun mixedWidthsKeepEveryPositionAndNullHint() {
        val sql = "select :bytes where id in (:scope.ids) and flag = :flag and code in (:bytes)"
        for (width in listOf(10, 100, 10, 100)) {
            val ids = Array<Int?>(width) { if (it % 3 == 0) null else it }
            val bytes = ByteArray(110 - width) { it.toByte() }
            val values = mapOf("bytes" to bytes, "scope" to mapOf("ids" to ids), "flag" to null)
            val parsed = parseSqlStatement(sql, values, setOf(1, 3))
            val first = List(width) { "?" }.joinToString()
            val last = List(bytes.size) { "?" }.joinToString()
            assertEquals("select ? where id in ($first) and flag = ? and code in ($last)", parsed.jdbcSql)
            val names = listOf("bytes") + List(width) { "scope.ids" } + "flag" + List(bytes.size) { "bytes" }
            assertEquals(names, parsed.jdbcParameterNames)
            assertSame(bytes, parsed.jdbcParamList[0])
            val expected = listOf<Any?>(bytes) + ids.asList() + listOf(null) + bytes.asList()
            assertEquals(expected, parsed.jdbcParamList.toList())
        }
    }

    /** The capacity computed at render time cannot freeze or truncate later map values. */
    @Test
    fun lazyMixedValuesCanGrowShrinkOrBecomeEmpty() {
        val sql = "select :first where id in (:ids) and name = :last"
        val input = mutableMapOf<String, Any?>("first" to 1, "last" to "end", "ids" to intArrayOf(1))
        fun parse() = parseSqlStatement(sql, input, setOf(1))
        val grown = parse()
        input["ids"] = linkedSetOf(9, 3, 5)
        assertEquals(listOf<Any?>(1, 9, 3, 5, "end"), grown.jdbcParamList.toList())
        assertEquals(listOf("first", "ids", "ids", "ids", "last"), grown.jdbcParameterNames)

        val shrunk = parse()
        input["ids"] = null
        assertEquals(listOf("first", "ids", "last"), shrunk.jdbcParameterNames)
        assertEquals(listOf<Any?>(1, null, "end"), shrunk.jdbcParamList.toList())
        val emptied = parse()
        input["ids"] = emptySet<Int>()
        assertFailsWith<InvalidDataAccessApiUsageException> { emptied.jdbcParamList }
        assertFailsWith<InvalidDataAccessApiUsageException> { emptied.jdbcParameterNames }
    }

    /**
     * A computed map can change a previously returned list as another name is read.
     * Copy its elements immediately, without pre-reading later entries to calculate size.
     */
    @Test
    fun eachOccurrenceIsReadAndCopiedInSqlOrder() {
        val ids = mutableListOf(4, 8)
        val calls = mutableListOf<String>()
        val input = object : Map<String, Any?> by emptyMap<String, Any?>() {
            override fun get(key: String): Any {
                calls.add(key)
                if (key == "ids") return ids
                ids[0] = 6
                return "tag"
            }
        }
        val sql = "select :ids, :tag, :ids"
        val row = parseSqlStatement(sql, input, setOf(0, 2))
        assertEquals(listOf("ids", "ids"), calls)
        calls.clear()
        assertEquals(listOf<Any?>(4, 8, "tag", 6, 8), row.jdbcParamList.toList())
        assertEquals(listOf("ids", "tag", "ids"), calls)
        calls.clear()
        assertEquals(listOf("ids", "ids", "tag", "ids", "ids"), row.jdbcParameterNames)
        assertEquals(listOf("ids", "ids"), calls)
    }

    /** Equal totals do not allow a tenant key to move into an ID predicate. */
    @Test
    fun executionRejectsRedistributedListWidths() {
        val sql = "select id where id in (:ids) and tenant in (:tenants)"
        val input = mutableMapOf("ids" to listOf(1, 2), "tenants" to listOf(3))
        val row = parseSqlStatement(sql, input, setOf(0, 1))
        assertEquals("select id where id in (?, ?) and tenant in (?)", row.jdbcSql)
        input["ids"] = listOf(1)
        input["tenants"] = listOf(2, 3)
        // The public lazy views still reflect edits, but the original SQL cannot execute them.
        assertEquals(listOf("ids", "tenants", "tenants"), row.jdbcParameterNames)
        assertEquals(listOf("ids", "ids", "tenants"), row.jdbcNamesForExecution())
        assertEquals(listOf(1, 2, 3), row.jdbcParamList.toList())
        assertFailsWith<InvalidDataAccessApiUsageException> { row.jdbcValuesForExecution() }

        val single = parseSqlStatement("select :ids", input, setOf(0))
        input["ids"] = listOf(6, 7)
        assertFailsWith<InvalidDataAccessApiUsageException> { single.jdbcValuesForExecution() }
    }

    /** A computed map can return different widths for two occurrences of the same key. */
    @Test
    fun repeatedNamesAreCheckedByOccurrenceWithoutLookingUpHints() {
        val sql = "select :ids, :ids"
        var reads = 0
        val source = object : Map<String, Any?> by emptyMap<String, Any?>() {
            override fun get(key: String): List<Int> = when (++reads) {
                1, 4 -> listOf(1, 2)
                2, 3 -> listOf(3)
                else -> error("unexpected lookup of $key")
            }
        }
        val row = parseSqlStatement(sql, source, setOf(0, 1))
        assertEquals(List(3) { "ids" }, row.jdbcNamesForExecution())
        assertEquals(2, reads)
        assertFailsWith<InvalidDataAccessApiUsageException> { row.jdbcValuesForExecution() }
        assertEquals(4, reads)
        // Batch validation must fail before producing a driver plan for the same input.
        reads = 0
        val task = KronosAtomicBatchTask(sql, arrayOf(source), listParameterOccurrences = setOf(0, 1))
        assertFailsWith<InvalidDataAccessApiUsageException> { task.planBatch() }
        assertEquals(4, reads)
    }

    /** Valid edited values bind once. Null hints are aligned with the validated widths. */
    @Test
    fun executionUsesTheObservedValuesAndOriginalNames() {
        val sql = "select :ids, :kind, :tenants"
        val values = mutableMapOf<String, Any?>("ids" to listOf(0, 1), "kind" to null, "tenants" to listOf(2))
        val row = parseSqlStatement(sql, values, setOf(0, 2))
        values["ids"] = listOf(null, 5)
        values["tenants"] = listOf(8)
        val bound = row.jdbcValuesForExecution()
        values.clear()
        assertSame(bound, row.jdbcValuesForExecution())
        assertEquals(listOf<Any?>(null, 5, null, 8), bound.toList())
        assertEquals(listOf("ids", "ids", "kind", "tenants"), row.jdbcNamesForExecution())
    }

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
