@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.foldRows
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.valueCodec
import org.h2.jdbcx.JdbcDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.util.UUID
import javax.sql.DataSource
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JdbcConsistencyTest {
    private val source = JdbcDataSource().apply { setURL("jdbc:h2:mem:${UUID.randomUUID()}") }

    private fun withTable(test: (KronosJdbcWrapper, Connection) -> Unit) {
        source.connection.use { observer ->
            observer.createStatement().use {
                it.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, v INTEGER)")
                it.execute("INSERT INTO t VALUES (1,0),(2,0),(3,2)")
            }
            test(KronosJdbcWrapper(source), observer)
        }
    }

    private fun Connection.values() = createStatement().use { statement ->
        statement.executeQuery("SELECT v FROM t ORDER BY id").use { rows ->
            buildList { while (rows.next()) add(rows.getInt(1)) }
        }
    }

    /**
     * The physical row number advances even when several children share one parent.
     * Duplicate labels remain addressable by position, including a null outer column.
     */
    @Test
    fun foldRowsGroupsInOrderWithoutReactivatingPreviousRows() = withTable { wrapper, _ ->
        val query = KronosQueryTask(KronosAtomicQueryTask(
            "SELECT p.id, c.id FROM t p LEFT JOIN t c ON p.v = c.v AND p.id < 3 ORDER BY p.id, c.id",
            targetType = typeOf<Int>()
        ))
        val accumulator = linkedMapOf<Int, MutableList<Int?>>()
        var previous: KronosRow? = null
        var count = 0
        val groups = query.foldRows(accumulator, wrapper) { parents, row ->
            // Explicit callbacks must never observe a row view reused for another iteration.
            previous?.let { expired -> assertFailsWith<IllegalStateException> { expired.rowNumber } }
            assertEquals(count++, row.rowNumber)
            previous = row
            parents.getOrPut(row.get<Int>(1)) { mutableListOf() }.add(row.get<Int?>(2))
            parents
        }
        assertSame(accumulator, groups)
        assertEquals(5, count)
        assertEquals(listOf(1, 2, 3), groups.keys.toList())
        assertEquals(listOf<Int?>(1, 2), groups.getValue(1).toList())
        assertEquals(listOf<Int?>(1, 2), groups.getValue(2).toList())
        assertEquals(listOf<Int?>(null), groups.getValue(3).toList())
        assertFailsWith<IllegalStateException> { checkNotNull(previous).get<Int>(1) }
    }

    /** A throwing reducer releases the row and cursor, leaving the transaction usable. */
    @Test
    fun foldRowsReleasesResourcesOnFailureAndKeepsEmptySeed() = withTable { wrapper, _ ->
        val task = KronosQueryTask(KronosAtomicQueryTask("SELECT id FROM t ORDER BY id", targetType = typeOf<Int>()))
        var escaped: KronosRow? = null
        val failure = IllegalArgumentException("stop")
        wrapper.transact {
            // Stop before consuming the last row. No failed callback may keep the current row live.
            val thrown = assertFailsWith<IllegalArgumentException> {
                task.foldRows(0, wrapper) { sum, row ->
                    escaped = row
                    if (row.rowNumber == 1) throw failure
                    sum + row.get<Int>(1)
                }
            }
            assertSame(failure, thrown)
            assertFailsWith<IllegalStateException> { checkNotNull(escaped).rowNumber }
            assertEquals(6, task.foldRows(0, wrapper) { sum, row -> sum + row.get<Int>(1) })
        }
        val seed = Any()
        val empty = KronosQueryTask(KronosAtomicQueryTask("SELECT id FROM t WHERE 1=0", targetType = typeOf<Int>()))
        assertSame(seed, empty.foldRows(seed, wrapper) { _, _ -> error("empty cursor") })
    }

    @Test
    fun mergedListsWithEqualBindingCountsStillRequireIdenticalExpandedSql() = withTable { wrapper, db ->
        fun update(value: Int, ids: List<Int>, old: List<Int>) = KronosAtomicActionTask(
            "UPDATE t SET v=:v WHERE id IN (:ids) AND v IN (:old)",
            mapOf("v" to value, "ids" to ids, "old" to old), listParameterOccurrences = setOf(1, 2)
        )
        val task = listOf(update(10, listOf(1, 2), listOf(0)), update(20, listOf(3), listOf(2, 10)))
        assertEquals(3, task.toKronosActionTask().execute(wrapper).affectedRows)
        assertEquals(listOf(10, 10, 20), db.values())
    }

    @Test
    fun shorterListsCannotInheritBindingsFromAnEarlierRow() = withTable { wrapper, db ->
        fun update(v: Int, vararg ids: Int) = KronosAtomicActionTask(
            "UPDATE t SET v=:v WHERE id IN (:ids)",
            mapOf("v" to v, "ids" to ids.toList()), listParameterOccurrences = setOf(1)
        )
        val task = listOf(update(10, 1, 2), update(20, 3)).toKronosActionTask()
        assertEquals(3, task.execute(wrapper).affectedRows)
        assertEquals(listOf(10, 10, 20), db.values())
    }

    @Test
    fun incompatibleDirectBatchFailsBeforeAnyChunkIsSent() = withTable { wrapper, db ->
        for ((first, last) in listOf(listOf(1, 2) to listOf(3), listOf(1) to listOf(2, 3))) {
            val task = KronosAtomicBatchTask("UPDATE t SET v=8 WHERE id IN (:ids)",
                Array(513) { mapOf("ids" to if (it < 512) first else last) }, listParameterOccurrences = setOf(0))
            assertFailsWith<IllegalArgumentException> { wrapper.batchUpdate(task) }
            assertEquals(listOf(0, 0, 2), db.values())
        }
    }

    @Test
    fun finalChunkFailureRollsBackEarlierChunks() = withTable { wrapper, db ->
        val task = KronosAtomicBatchTask("INSERT INTO t VALUES (:id, 0)",
            Array(513) { mapOf("id" to if (it == 512) 1 else it + 4) })
        assertFailsWith<KronosJdbcException> { wrapper.batchUpdate(task) }
        assertEquals(listOf(0, 0, 2), db.values())
    }

    @Test
    fun generatedKeyStateIsClearedEvenOnZeroRowInsert() = withTable { wrapper, _ ->
        wrapper.update(KronosAtomicActionTask("CREATE TABLE g(id BIGINT GENERATED BY DEFAULT AS IDENTITY, v INT)"))
        val task = KronosAtomicActionTask("INSERT INTO g(v) SELECT 5 WHERE NOT EXISTS(SELECT 1 FROM g)",
            operationType = KOperationType.INSERT, generatedKeyField = Field("id"))
        assertEquals(1, wrapper.update(task))
        assertEquals(1L, task.lastInsertId)
        assertEquals(0, wrapper.update(task))
        assertNull(task.lastInsertId)
        assertTrue(task.generatedKeys.isEmpty())
    }

    @Test
    fun deadlineIsEnforcedBothBeforeStatementAndBeforeCommit() = withTable { wrapper, db ->
        wrapper.config.statement.queryTimeoutSeconds = 0
        assertFailsWith<SQLTimeoutException> { wrapper.transact(timeout = 0) { Unit } }
        assertFailsWith<KronosJdbcException> { wrapper.transact(timeout = 0) { wrapper.update(KronosAtomicActionTask("DELETE FROM t")) } }
        assertEquals(listOf(0, 0, 2), db.values())
    }

    @Test
    fun rollbackFailureEvictsWithoutResettingAndPreservesBothErrors() = withTable { _, db ->
        val calls = mutableListOf<String>()
        val wrapper = failingWrapper("rollback", calls)
        val error = assertFailsWith<IllegalStateException> {
            wrapper.transact {
                wrapper.update(KronosAtomicActionTask("UPDATE t SET v=77"))
                error("original")
            }
        }
        assertEquals("original", error.message)
        assertEquals("rollback", error.suppressed.first().message)
        assertFalse("setAutoCommit:true" in calls)
        assertTrue("abort" in calls)
        assertEquals(listOf(0, 0, 2), db.values())
    }

    @Test
    fun connectionResetFailurePreservesBusinessErrorAndSurfacesAfterCommit() = withTable { _, _ ->
        val calls = mutableListOf<String>()
        val reset = "setAutoCommit:true"
        val wrapper = failingWrapper(reset, calls)
        val failure = assertFailsWith<IllegalStateException> {
            wrapper.transact { error("business failure") }
        }
        assertEquals("business failure", failure.message)
        assertEquals(reset, failure.suppressed.single().message)
        assertTrue("rollback" in calls)
        calls.clear()
        val cleanup = assertFailsWith<SQLException> { wrapper.transact { Unit } }
        assertEquals(reset, cleanup.message)
        assertTrue("commit" in calls)
        assertEquals(1, calls.count { it == "close" })
    }

    @Test
    fun initializationFailuresReleaseOwnedResources() = withTable { _, _ ->
        val calls = mutableListOf<String>()
        val wrapper = failingWrapper("getTransactionIsolation", calls)
        // Default transactions do not query isolation. Explicit isolation must read and restore it.
        assertFailsWith<SQLException> { wrapper.transact(TransactionIsolation.READ_COMMITTED) { Unit } }
        assertEquals(1, calls.count { it == "close" })
        val failing = failingWrapper("setFetchSize", calls)
        failing.config.statement.fetchSize = 10
        assertFailsWith<KronosJdbcException> { failing.update(KronosAtomicActionTask("DELETE FROM t")) }
        assertEquals(1, calls.count { it == "statement.close" })
    }

    @Test
    fun exactScalarReadsObserveCodecChangesBetweenRows() = withTable { wrapper, _ ->
        val task = KronosAtomicQueryTask("SELECT id, id AS seq FROM t ORDER BY id", targetType = typeOf<Any?>())
        var conversions = 0
        val values = wrapper.toList(task) { row ->
            if (row.get<Int>("seq") != 2) return@toList row.get<Int>("id")
            val registration = Kronos.registerValueCodec(valueCodec(
                supports = { _, context -> context.targetType == typeOf<Int>() },
                convert = { value, _ -> conversions++; (value as Int) + 10 }
            ))
            try {
                val decoded = row.get<Int>("id")
                assertEquals(decoded, row.get(1, typeOf<Int>()))
                decoded
            } finally {
                registration.close()
            }
        }
        assertEquals(listOf(1, 12, 3), values)
        assertEquals(1, conversions)
    }

    @Test
    fun valueDependentScalarCodecMatchesOncePerCellEvenAfterAnEarlierMiss() = withTable { wrapper, _ ->
        val task = KronosAtomicQueryTask("SELECT id FROM t ORDER BY id", targetType = typeOf<Any?>())
        val seen = mutableListOf<Any>()
        val fallback = Kronos.registerValueCodec(valueCodec(
            supports = { _, context -> context.targetType == typeOf<String>() },
            convert = { _, _ -> error("unrelated codec") }
        ))
        val selective = Kronos.registerValueCodec(valueCodec(
            supports = { value, _ -> seen.add(value); value == 2 },
            convert = { _, _ -> 12 }
        ))
        try {
            val values = wrapper.toList(task) { row ->
                val value = row.get<Int>("id")
                assertEquals(value, row.get(1, typeOf<Int>()))
                value
            }
            assertEquals(listOf(1, 12, 3), values)
            assertEquals(listOf<Any>(1, 2, 3), seen)
        } finally {
            selective.close()
            fallback.close()
        }
    }

    @Test
    fun scalarReadsPreserveNullableValuesAndDriverNumberConversions() = withTable { wrapper, _ ->
        val sql = "SELECT id, CAST(id AS BIGINT) AS n, CAST(NULL AS INTEGER) AS missing FROM t ORDER BY id"
        val task = KronosAtomicQueryTask(sql, targetType = typeOf<Any?>())
        val values = wrapper.toList(task) { row ->
            assertNull(row.get<Int?>("missing"))
            assertEquals(row.get("id", typeOf<Int>()), row.get<Int>("n"))
            row.get<Int?>("id")
        }
        assertEquals(listOf(1, 2, 3), values)
    }

    @Test
    fun namedRowReadsPreferExactLabelsAndRejectAmbiguity() = withTable { wrapper, _ ->
        fun query(sql: String) = KronosAtomicQueryTask(sql, targetType = typeOf<Any?>())
        val task = query("""SELECT id AS "Name", v AS "NAME" FROM t ORDER BY id""")
        assertEquals(listOf(1, 2, 3), wrapper.toList(task) { it.get<Int>("Name") })
        assertFailsWith<IllegalArgumentException> { wrapper.toList(task) { it.get<Int>("name") } }
        assertFailsWith<IllegalArgumentException> { wrapper.toList(task) { it.get<Int>("missing") } }
        assertFailsWith<IllegalArgumentException> {
            wrapper.toList(query("SELECT id AS a, v AS a FROM t")) { it.get<Int>("A") }
        }
    }

    private fun failingWrapper(fail: String, calls: MutableList<String>): KronosJdbcWrapper {
        fun <T> instrument(type: Class<T>, delegate: T): T =
            type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                calls += when {
                    method.name == "setAutoCommit" -> "setAutoCommit:${args!![0]}"
                    type == PreparedStatement::class.java -> "statement.${method.name}"
                    else -> method.name
                }
                if (method.name == fail || calls.last() == fail) throw SQLException(fail)
                val result = try {
                    method.invoke(delegate, *(args ?: emptyArray()))
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
                if (result is PreparedStatement) instrument(PreparedStatement::class.java, result) else result
            })
        val dataSource = object : DataSource by source {
            override fun getConnection(): Connection = instrument(Connection::class.java, source.connection)
        }
        return KronosJdbcWrapper(dataSource).also { calls.clear() }
    }
}
