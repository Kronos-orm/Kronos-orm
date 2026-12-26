@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.beans.task

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.database.SqlExecutor
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.QueryType
import com.kotlinorm.enums.TransactionIsolation
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.enums.ValueCodecOrigin
import com.kotlinorm.exceptions.ValueMappingException
import com.kotlinorm.exceptions.ConflictingResultColumnLabels
import com.kotlinorm.interfaces.KAtomicActionTask
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.decodeDatabaseValue
import com.kotlinorm.utils.execute
import com.kotlinorm.utils.handleLogResult
import java.time.LocalDateTime
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class TaskAndSqlExecutorBehaviorTest {
    /** The same column must consult live codecs, labels and time-zone state on each read. */
    @Test
    fun exactScalarDecoderMatchesEachValueAndPreservesCurrentFailureContext() {
        val column = ResultColumnMetadata(typeOf<Int>())
        val originalZone = Kronos.timeZone
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, context ->
                assertEquals(typeOf<Int>(), context.targetType)
                if (value == 3) error("probe")
                value == 2
            },
            convert = { _, _ -> 12 }
        ))
        try {
            assertEquals(1, decodeDatabaseValue(1, column, valueName = "first"))
            Kronos.timeZone = if (originalZone == "UTC") "Asia/Shanghai" else "UTC"
            assertEquals(12, decodeDatabaseValue(2, column, valueName = "second"))
            val failure = assertFailsWith<ValueMappingException> { decodeDatabaseValue(3, column, valueName = "third") }
            assertEquals("third", failure.valueName)
            assertEquals("probe", failure.cause?.message)
        } finally {
            Kronos.timeZone = originalZone
            registration.close()
        }
        assertEquals(2, decodeDatabaseValue(2, column, valueName = "second"))
    }

    @Test
    fun batchCountsSeparateKnownRowsFromUnknownSuccessAndRejectFailures() {
        val task = KronosAtomicBatchTask("UPDATE user SET name = :name", Array(2) { mapOf("name" to "test") })
        for ((counts, expected) in listOf(intArrayOf(1, -2) to (1 to 1), intArrayOf(-2, -2) to (0 to 2))) {
            val result = task.execute(RecordingWrapper(batchResult = counts))
            assertEquals(expected, result.affectedRows to result.unknownRowCountEntries)
        }
        assertFailsWith<IllegalStateException> { task.execute(RecordingWrapper(batchResult = intArrayOf(1, -3))) }
    }

    @Test
    fun payloadBudgetLimitsChunksWithoutSplittingOneRow() {
        val payload = ByteArray(3 * 1024 * 1024)
        val task = KronosAtomicBatchTask("INSERT INTO t VALUES (:bytes)", Array(3) { mapOf("bytes" to payload) })
        assertEquals(listOf(0..0, 1..1, 2..2), task.planBatch()?.chunks)
    }

    /** Split only at adjacent shape changes and keep unknown success counts out of affected rows. */
    @Test
    fun expandedBatchesPreserveBindingOrderAndSplitAtShapeChanges() {
        val sql = "UPDATE t SET v = :v WHERE id IN (:ids)"
        val rows = listOf(2, 2, 1, 1, 2).mapIndexed { index, size ->
            mapOf("v" to index, "ids" to (1..size).toList())
        }
        val task = KronosActionTask()
        rows.mapTo(task.atomicTasks) { KronosAtomicActionTask(sql, it, listParameterOccurrences = setOf(1)) }
        val wrapper = RecordingWrapper(batchResult = intArrayOf(1, -2))
        val result = task.execute(wrapper)

        assertEquals(3 to 2, result.affectedRows to result.unknownRowCountEntries)
        assertEquals(rows.last(), wrapper.actions.single().paramMap)
        assertEquals(rows.dropLast(1).chunked(2), wrapper.batchActions.map { it.executionEntries })
        val plans = wrapper.batchActions.map { requireNotNull(it.planBatch()) }
        assertEquals(listOf("UPDATE t SET v = ? WHERE id IN (?, ?)", "UPDATE t SET v = ? WHERE id IN (?)"),
            plans.map { it.jdbcSql })
        assertEquals(listOf("v", "ids", "ids"), plans.first().names)
        assertEquals(listOf(0, 1, 2), plans.first().values(0).toList())
        assertEquals(listOf(1, 1, 2), plans.first().values(1).toList())
    }

    @Test
    fun equalBindingCountsCannotMaskDifferentListPositions() {
        val task = KronosAtomicBatchTask(
            "DELETE FROM t WHERE a IN (:a) AND b IN (:b)",
            arrayOf(
                mapOf("a" to listOf(1), "b" to listOf(2, 3)),
                mapOf("a" to listOf(1, 2), "b" to listOf(3))
            ),
            listParameterOccurrences = setOf(0, 1)
        )
        assertFailsWith<IllegalArgumentException> { task.planBatch() }
    }

    /** Check both sides of the row, value count and estimated payload limits. */
    @Test
    fun batchPlanningHandlesEmptyInputsAndExactLimits() {
        val task = KronosAtomicBatchTask("DELETE FROM t WHERE id IN (:ids)")
        assertEquals(null, task.planBatch())
        assertEquals(null, task.copy(paramMapArr = emptyArray()).planBatch())
        val ids = List(KronosAtomicBatchTask.MAX_BINDINGS / 2) { it }
        val expanded = task.copy(paramMapArr = Array(3) { mapOf("ids" to ids) }, listParameterOccurrences = setOf(0))
        assertEquals(listOf(0..1, 2..2), expanded.planBatch()?.chunks)
        val limit = KronosAtomicBatchTask.MAX_ROWS
        val scalar = task.copy(paramMapArr = Array(limit + 1) { mapOf("ids" to it) })
        assertEquals(listOf(0 until limit, limit..limit), scalar.planBatch()?.chunks)
        assertEquals(listOf(limit), requireNotNull(scalar.planBatch()).values(limit).toList())
        val oversized = "x".repeat(1024 * 1024 + 1)
        val text = KronosAtomicBatchTask("INSERT INTO t VALUES (:v)", Array(2) { mapOf("v" to oversized) })
        assertEquals(listOf(0..0, 1..1), text.planBatch()?.chunks)
    }

    /** Empty plans still complete. Nonempty groups must preserve their own metadata. */
    @Test
    fun actionGroupsRespectMetadataAndEmptyPlansStillRunHooks() {
        val wrapper = RecordingWrapper()
        val task = KronosActionTask()
        val callbacks = mutableListOf<Int>()
        task.doAfterExecute { callbacks.add(affectedRows) }.execute(wrapper)
        assertEquals(listOf(0), callbacks)
        val row = KronosAtomicActionTask("INSERT INTO t VALUES (:id)", mapOf("id" to 1), KOperationType.INSERT)
        task.atomicTasks.addAll(listOf(
            row, row.copy(generatedKeyField = Field("id")), row,
            row.copy(stash = mutableMapOf("custom" to true)),
            row.copy(operationType = KOperationType.UPDATE)
        ))
        task.execute(wrapper)
        assertEquals(listOf(0, 5), callbacks)
        assertEquals<List<KAtomicActionTask>>(task.atomicTasks, wrapper.actions)
        assertEquals(emptyList(), wrapper.batchActions)
    }

    /** A second execution replays the original child plans, not the prior expanded list. */
    @Test
    fun mergedHooksStayLocalToEachAttempt() {
        val events = mutableListOf<String>()
        val first = KronosAtomicActionTask("first").toKronosActionTask().doBeforeExecute {
            atomicTasks += KronosAtomicActionTask("added")
            doAfterExecute { events += "first:$affectedRows" }
        }
        val second = KronosAtomicActionTask("second").toKronosActionTask()
            .doAfterExecute { events += "second:$affectedRows" }
        val merged = listOf(first, second).merge()
        val wrapper = RecordingWrapper()
        repeat(2) { assertEquals(3, merged.execute(wrapper).affectedRows) }
        assertEquals(List(2) { listOf("first", "added", "second") }.flatten(), wrapper.actions.map { it.sql })
        assertEquals(listOf("first:3", "second:3", "first:3", "second:3"), events)
    }

    /** Planning must not consume a row's sole iterator before its chunk is bound. */
    @Test
    fun expandedBatchReusesSinglePassInputs() {
        fun row(value: Int): Map<String, Any?> {
            val sequence = sequenceOf(value, value + 1).constrainOnce()
            return mapOf("ids" to sequence.asIterable())
        }
        val sql = "DELETE FROM t WHERE id IN (:ids)"
        val entries = arrayOf(row(1), row(3))
        val actions = entries.map { KronosAtomicActionTask(sql, it, listParameterOccurrences = setOf(0)) }
        assertEquals<List<KAtomicActionTask>>(actions, actions.adjacentActions())
        val batch = KronosAtomicBatchTask(sql, entries, listParameterOccurrences = setOf(0))
        val plan = requireNotNull(batch.planBatch())
        assertEquals(listOf(1, 2), plan.values(0).toList())
        assertEquals(listOf(3, 4), plan.values(1).toList())
    }

    /**
     * MySQL treats the suffix as a comment. The default parser sees a second parameter.
     * A scalar fast path cannot reuse the first row's offsets in either order.
     */
    @Test
    fun dialectSpecificOffsetsSplitGroupsAndRejectMixedBatchPlans() {
        val sql = "DELETE FROM t WHERE id = :id # :comment"
        val layout = requireNotNull(NamedParameterUtils.dialectLayout(sql, SqlDialect.MySql))
        val mysql = NamedParameterUtils.DialectBindings(sql, layout, mutableMapOf("id" to 1))
        val ordinary = mapOf<String, Any?>("id" to 2, "comment" to 3)
        for (rows in listOf(listOf(mysql, ordinary), listOf(ordinary, mysql))) {
            val actions = rows.map { KronosAtomicActionTask(sql, it) }
            assertEquals<List<KAtomicActionTask>>(actions, actions.adjacentActions())
            val task = KronosAtomicBatchTask(sql, rows.toTypedArray())
            assertFailsWith<IllegalArgumentException> { task.planBatch() }
        }
    }

    private enum class RawStatus {
        ACTIVE,
        BLOCKED
    }

    @Test
    fun `atomic query rejects result labels that differ only by case`() {
        val failure = assertFailsWith<ConflictingResultColumnLabels> {
            KronosAtomicQueryTask(
                sql = "SELECT first_name AS Name, last_name AS name",
                targetType = typeOf<Map<String, Any?>>(),
                resultColumns = mapOf(
                    "Name" to ResultColumnMetadata(typeOf<String>(), columnLabel = "Name"),
                    "name" to ResultColumnMetadata(typeOf<String>(), columnLabel = "name")
                )
            )
        }

        assertEquals(listOf("Name", "name"), failure.labels)
    }

    /**
     * One prepared task can be executed with different types and tenants. The
     * SQL copy is private to the execution, while planned labels and stash
     * remain shared. Explicit metadata takes priority over a matching plan.
     */
    @Test
    fun typedTerminalsKeepOnlyMatchingDescriptors() {
        val planned = StaticTypeInfo(StaticTypeRef("kotlin.String", false))
        val explicit = planned.copy()
        val source = KronosAtomicQueryTask(
            sql = "SELECT value",
            targetType = typeOf<String>(),
            targetTypeInfo = planned,
            resultColumns = mapOf("value" to ResultColumnMetadata(typeOf<String>()))
        )
        val task = KronosQueryTask(source)
        val text = RecordingWrapper(typedListResult = listOf("value"))
        val number = RecordingWrapper(objectResult = 42L)

        // Supplying null prevents the compiler from filling the omitted descriptor.
        assertEquals(listOf("value"), task.toList<String>(text, targetTypeInfo = null))
        val first = text.queries.single() as KronosAtomicQueryTask
        assertSame(planned, first.targetTypeInfo)
        assertSame(source.resultColumns, first.resultColumns)
        assertSame(source.stash, first.stash)
        first.sql = "SELECT rewritten"

        assertEquals(42L, with(number) { task.first<Long>(targetTypeInfo = null) })
        assertEquals("SELECT value", number.queries.single().sql)
        assertEquals(null, number.queries.single().targetTypeInfo)
        assertEquals(listOf("value"), task.toList<String>(text, explicit))
        assertSame(explicit, text.queries.last().targetTypeInfo)
        assertEquals("SELECT value", source.sql)
        assertEquals(null, task.firstOrNull<String>(text, targetTypeInfo = null))
        assertEquals(typeOf<String?>(), text.queries.last().targetType)
        assertEquals(null, text.queries.last().targetTypeInfo)
    }

    @Test
    fun `query task executes all query variants with hooks and events`() {
        val wrapper = RecordingWrapper(
            listResult = listOf(mapOf("id" to 1)),
            typedListResult = listOf("row"),
            mapResult = mapOf("id" to 1),
            objectResult = "one"
        )
        val atomic = KronosAtomicQueryTask(
            "SELECT * FROM user WHERE id = :id",
            mapOf("id" to 1),
            targetType = typeOf<Map<String, Any?>>()
        )
        val task = KronosQueryTask(atomic)
        val events = mutableListOf<String>()
        val oldBeforeEvents = QueryEvent.beforeQueryEvents.toList()
        val oldAfterEvents = QueryEvent.afterQueryEvents.toList()
        QueryEvent.beforeQueryEvents.clear()
        QueryEvent.afterQueryEvents.clear()
        QueryEvent.beforeQueryEvents += { queryTask, _ -> events += "globalBefore:${queryTask.sql}" }
        QueryEvent.afterQueryEvents += { queryTask, _ -> events += "globalAfter:${queryTask.sql}" }

        try {
            task.doBeforeQuery { events += "before:${component1()}" }
                .doAfterQuery { queryType, _ -> events += "after:$queryType" }

            assertEquals(listOf(mapOf("id" to 1)), task.toMapList(wrapper))
            assertEquals(listOf("row"), task.toList<String>(wrapper))
            assertEquals(mapOf("id" to 1), task.toMap(wrapper))
            assertEquals(mapOf("id" to 1), task.toMapOrNull(wrapper))
            assertEquals("one", task.first<String>(wrapper))
            assertEquals("one", task.firstOrNull<String>(wrapper))
            assertEquals(
                listOf(
                    "before:SELECT * FROM user WHERE id = :id",
                    "globalBefore:SELECT * FROM user WHERE id = :id",
                    "globalAfter:SELECT * FROM user WHERE id = :id",
                    "after:ToMapList",
                    "before:SELECT * FROM user WHERE id = :id",
                    "globalBefore:SELECT * FROM user WHERE id = :id",
                    "globalAfter:SELECT * FROM user WHERE id = :id",
                    "after:ToList",
                    "before:SELECT * FROM user WHERE id = :id",
                    "globalBefore:SELECT * FROM user WHERE id = :id",
                    "globalAfter:SELECT * FROM user WHERE id = :id",
                    "after:ToMap",
                    "before:SELECT * FROM user WHERE id = :id",
                    "globalBefore:SELECT * FROM user WHERE id = :id",
                    "globalAfter:SELECT * FROM user WHERE id = :id",
                    "after:ToMap",
                    "before:SELECT * FROM user WHERE id = :id",
                    "globalBefore:SELECT * FROM user WHERE id = :id",
                    "globalAfter:SELECT * FROM user WHERE id = :id",
                    "after:First",
                    "before:SELECT * FROM user WHERE id = :id",
                    "globalBefore:SELECT * FROM user WHERE id = :id",
                    "globalAfter:SELECT * FROM user WHERE id = :id",
                    "after:First"
                ),
                events
            )
            assertEquals("SELECT * FROM user WHERE id = :id", task.component1())
            assertEquals(mapOf("id" to 1), task.component2())
            assertEquals(task, task.component3())
        } finally {
            QueryEvent.beforeQueryEvents.clear()
            QueryEvent.beforeQueryEvents.addAll(oldBeforeEvents)
            QueryEvent.afterQueryEvents.clear()
            QueryEvent.afterQueryEvents.addAll(oldAfterEvents)
        }
    }

    @Test
    fun `query task throws exact no result errors`() {
        val wrapper = RecordingWrapper()
        val task = KronosQueryTask(KronosAtomicQueryTask("SELECT * FROM missing", targetType = typeOf<String>()))

        assertEquals(
            "No result found for query: SELECT * FROM missing",
            assertFailsWith<NoSuchElementException> { task.toMap(wrapper) }.message
        )
        assertEquals(
            "No result found for query: SELECT * FROM missing",
            assertFailsWith<NoSuchElementException> { task.first<String>(wrapper) }.message
        )
    }

    @Test
    fun `batch task parses arrays and rejects single parsed access`() {
        val task = KronosAtomicBatchTask(
            sql = "UPDATE user SET name = :name WHERE id = :id",
            paramMapArr = arrayOf(
                linkedMapOf("name" to "alpha", "id" to 1),
                linkedMapOf("name" to "beta", "id" to 2)
            ),
            operationType = KOperationType.UPDATE
        )
        val same = KronosAtomicBatchTask(
            sql = "UPDATE user SET name = :name WHERE id = :id",
            paramMapArr = arrayOf(
                linkedMapOf("name" to "alpha", "id" to 1),
                linkedMapOf("name" to "beta", "id" to 2)
            ),
            operationType = KOperationType.UPDATE
        )

        val (jdbcSql, jdbcParams) = task.parsedArr()

        assertEquals("UPDATE user SET name = ? WHERE id = ?", jdbcSql)
        assertEquals(
            listOf(listOf("alpha", 1), listOf("beta", 2)),
            jdbcParams.map { it.toList() }
        )
        // Exercise the compatibility getter while its replacement remains a batch of maps.
        @Suppress("DEPRECATION")
        val singleEntryCompatibilityView = task.paramMap
        assertEquals(emptyMap(), singleEntryCompatibilityView)
        assertEquals(task, same)
        assertEquals(task.hashCode(), same.hashCode())
        assertEquals(false, task == same.copy(sql = "DELETE FROM user WHERE id = :id"))
        assertEquals(
            "Please use `parsedArr()` instead of `parsed()`",
            assertFailsWith<UnsupportedOperationException> { task.parsed() }.message
        )
    }

    @Test
    fun `sql executor extension methods create exact atomic tasks`() {
        val wrapper = RecordingWrapper(
            listResult = listOf(mapOf("id" to 1, "score" to null)),
            typedListResult = listOf("row"),
            mapResult = mapOf("id" to 1, "score" to null),
            objectResult = "one",
            updateResult = 3,
            batchResult = intArrayOf(1, 2)
        )

        with(SqlExecutor) {
            val expectedRows = listOf(mapOf("id" to 1, "score" to null))
            val expectedRow = mapOf("id" to 1, "score" to null)
            assertEquals(expectedRows, wrapper.toMapList("SELECT * FROM user", mapOf("id" to 1)))
            assertEquals(expectedRow, wrapper.toMap("SELECT * FROM user WHERE id = :id", mapOf("id" to 1)))
            assertEquals(expectedRow, wrapper.toMapOrNull("SELECT * FROM user WHERE id = :id", mapOf("id" to 1)))
            assertEquals(listOf("row"), wrapper.toList<String>("SELECT name FROM user"))
            assertEquals("one", wrapper.first<String>("SELECT name FROM user LIMIT 1"))
            assertEquals("one", wrapper.firstOrNull<String>("SELECT name FROM user LIMIT 1"))
            assertEquals(expectedRows, wrapper.query("SELECT * FROM user", mapOf("id" to 1)))
            assertEquals(expectedRow, wrapper.queryMap("SELECT * FROM user WHERE id = :id", mapOf("id" to 1)))
            assertEquals(expectedRow, wrapper.queryMapOrNull("SELECT * FROM user WHERE id = :id", mapOf("id" to 1)))
            assertEquals(listOf("row"), wrapper.queryList<String>("SELECT name FROM user"))
            assertEquals("one", wrapper.queryOne<String>("SELECT name FROM user LIMIT 1"))
            assertEquals("one", wrapper.queryOneOrNull<String>("SELECT name FROM user LIMIT 1"))
            assertEquals(3, wrapper.execute("UPDATE user SET name = :name", mapOf("name" to "alpha")))
            assertContentEquals(
                intArrayOf(1, 2),
                wrapper.batchExecute(
                    "UPDATE user SET name = :name WHERE id = :id",
                    arrayOf(mapOf("name" to "alpha", "id" to 1), mapOf("name" to "beta", "id" to 2))
                )
            )
        }

        assertEquals(
            listOf(
                QueryTaskShape("SELECT * FROM user", mapOf("id" to 1), typeOf<Map<String, Any?>>()),
                QueryTaskShape("SELECT * FROM user WHERE id = :id", mapOf("id" to 1), typeOf<Map<String, Any?>>()),
                QueryTaskShape("SELECT * FROM user WHERE id = :id", mapOf("id" to 1), typeOf<Map<String, Any?>?>()),
                QueryTaskShape("SELECT name FROM user", emptyMap(), typeOf<String>()),
                QueryTaskShape("SELECT name FROM user LIMIT 1", emptyMap(), typeOf<String>()),
                QueryTaskShape("SELECT name FROM user LIMIT 1", emptyMap(), typeOf<String?>()),
                QueryTaskShape("SELECT * FROM user", mapOf("id" to 1), typeOf<Map<String, Any?>>()),
                QueryTaskShape("SELECT * FROM user WHERE id = :id", mapOf("id" to 1), typeOf<Map<String, Any?>>()),
                QueryTaskShape("SELECT * FROM user WHERE id = :id", mapOf("id" to 1), typeOf<Map<String, Any?>?>()),
                QueryTaskShape("SELECT name FROM user", emptyMap(), typeOf<String>()),
                QueryTaskShape("SELECT name FROM user LIMIT 1", emptyMap(), typeOf<String>()),
                QueryTaskShape("SELECT name FROM user LIMIT 1", emptyMap(), typeOf<String?>())
            ),
            wrapper.queries.map { QueryTaskShape(it.sql, it.paramMap, it.targetType) }
        )
        assertEquals(
            listOf(ActionTaskShape("UPDATE user SET name = :name", mapOf("name" to "alpha"), KOperationType.UPDATE)),
            wrapper.actions.map { ActionTaskShape(it.sql, it.paramMap, it.operationType) }
        )
        assertEquals(
            listOf(
                BatchTaskShape(
                    "UPDATE user SET name = :name WHERE id = :id",
                    listOf(mapOf("name" to "alpha", "id" to 1), mapOf("name" to "beta", "id" to 2)),
                    KOperationType.UPDATE
                )
            ),
            wrapper.batchActions.map {
                BatchTaskShape(it.sql, it.paramMapArr?.toList().orEmpty(), it.operationType)
            }
        )
    }

    @Test
    fun `row mapper task preserves a nullable mapper value and distinguishes empty rows`() {
        val row = TestKronosRow(0, listOf("name" to "Ada"))
        val wrapper = RowMappingWrapper(listOf(row))
        val task = KronosQueryTask(
            KronosAtomicQueryTask("SELECT name FROM user", targetType = typeOf<String>())
        )

        assertEquals(listOf("Ada"), task.toList(wrapper) { it.get<String>("name") })
        assertEquals(null, task.first<String?>(wrapper) { null })
        assertEquals(null, task.firstOrNull<String?>(wrapper) { null })

        val emptyWrapper = RowMappingWrapper()
        assertEquals(
            "No result found for query: SELECT name FROM user",
            assertFailsWith<NoSuchElementException> {
                task.first<String>(emptyWrapper) { it.get<String>("name") }
            }.message
        )
        assertEquals(null, task.firstOrNull<String>(emptyWrapper) { it.get<String>("name") })
        assertEquals(
            "KronosRow mapping requires a KronosRowMappingDataSourceWrapper, such as KronosJdbcWrapper",
            assertFailsWith<UnsupportedOperationException> {
                task.toList(RecordingWrapper()) { it.get<String>("name") }
            }.message
        )
    }

    /**
     * Existing row connectors can reduce through their mapper. Observe the final value, including
     * a legitimate null, exactly once. A rejected or failed reduction never runs success hooks.
     */
    @Test
    fun foldRowsPreservesHooksAndMapperOnlyWrappers() {
        val wrapper = RowMappingWrapper(
            listOf(TestKronosRow(0, listOf("v" to 4)), TestKronosRow(1, listOf("v" to 6)))
        )
        val events = mutableListOf<String>()
        val task = KronosQueryTask(KronosAtomicQueryTask("SELECT v FROM t", targetType = typeOf<Int>()))
            .doBeforeQuery { events.add("before") }
            .doAfterQuery { type, _ -> events.add("after $type $this") }
        val log = handleLogResult
        try {
            handleLogResult = { _, result, type -> events.add("log $type $result") }
            // Context selection must choose this mapper-only wrapper over any global default.
            val value = with(wrapper) {
                task.foldRows(1) { result, row ->
                    events.add("row ${row.rowNumber}")
                    result * 10 + row.get<Int>(1)
                }
            }
            assertEquals(146, value)
            assertEquals(listOf("before", "row 0", "row 1", "log Fold 146", "after Fold 146"), events)
            events.clear()
            assertEquals(null, task.foldRows<Int?>(3, wrapper) { _, _ -> null })
            assertEquals(listOf("before", "log Fold null", "after Fold null"), events)

            events.clear()
            assertFailsWith<IllegalStateException> { task.foldRows(0, wrapper) { _, _ -> error("stop") } }
            assertEquals(listOf("before"), events)
            assertEquals(3, wrapper.rowMappingTasks.size)
            assertFailsWith<UnsupportedOperationException> {
                task.foldRows(0, RecordingWrapper()) { _, _ -> error("no row support") }
            }
            // Cascades need complete entities. Reject this combination before entering hooks.
            events.clear()
            task.supportsKronosRowMapping = false
            assertFailsWith<UnsupportedOperationException> { task.foldRows(0, wrapper) { _, _ -> 0 } }
            assertEquals(emptyList(), events)
            assertEquals(3, wrapper.rowMappingTasks.size)
        } finally {
            handleLogResult = log
        }
    }

    @Test
    fun `row mapper first hooks and logging observe mapper values instead of presence markers`() {
        val observed = mutableListOf<Pair<Any?, QueryType>>()
        val logged = mutableListOf<Pair<Any?, QueryType?>>()
        val previousLogResult = handleLogResult
        fun task() = KronosQueryTask(
            KronosAtomicQueryTask("SELECT name FROM user", targetType = typeOf<String>())
        ).doAfterQuery(afterHook@{ queryType, _ ->
            observed += this@afterHook to queryType
        })

        handleLogResult = { _, result, queryType ->
            logged += result to queryType
        }
        try {
            assertEquals(
                "Ada",
                task().first(RowMappingWrapper(listOf(TestKronosRow(0, listOf("name" to "Ada"))))) {
                    it.get<String>("name")
                }
            )
            assertEquals(
                null,
                task().firstOrNull<String?>(
                    wrapper = RowMappingWrapper(listOf(TestKronosRow(0, listOf("name" to "Ada")))),
                    mapper = { null }
                )
            )
            assertEquals(null, task().firstOrNull<String>(RowMappingWrapper()) { it.get<String>("name") })
            assertFailsWith<NoSuchElementException> {
                task().first<String>(RowMappingWrapper()) { it.get<String>("name") }
            }

            val expectedResults: List<Pair<Any?, QueryType>> = listOf(
                "Ada" to QueryType.First,
                null to QueryType.First,
                null to QueryType.First,
                null to QueryType.First
            )
            val expectedLogged: List<Pair<Any?, QueryType?>> = expectedResults.map { (result, queryType) ->
                result to queryType
            }
            assertEquals(expectedResults, observed)
            assertEquals(expectedLogged, logged)
            assertEquals(false, observed.any { (result, _) -> result is KronosRowFirstResult<*> })
            assertEquals(false, logged.any { (result, _) -> result is KronosRowFirstResult<*> })
        } finally {
            handleLogResult = previousLogResult
        }
    }

    @Test
    fun `raw SQL row mapper uses the generic row task contract`() {
        val wrapper = RowMappingWrapper(listOf(TestKronosRow(0, listOf("name" to "Ada"))))

        with(SqlExecutor) {
            assertEquals(
                listOf("Ada"),
                wrapper.toList("SELECT name FROM user WHERE id = :id", mapOf("id" to 7)) {
                    it.get<String>("name")
                }
            )
            assertEquals("Ada", wrapper.first("SELECT name FROM user") { it.get<String>("name") })
            assertEquals("Ada", wrapper.firstOrNull("SELECT name FROM user") { it.get<String>("name") })
        }

        assertEquals(
            listOf(
                QueryTaskShape("SELECT name FROM user WHERE id = :id", mapOf("id" to 7), typeOf<Any?>()),
                QueryTaskShape("SELECT name FROM user", emptyMap(), typeOf<Any?>()),
                QueryTaskShape("SELECT name FROM user", emptyMap(), typeOf<Any?>())
            ),
            wrapper.rowMappingTasks.map { QueryTaskShape(it.sql, it.paramMap, it.targetType) }
        )
    }

    @Test
    fun `raw sql encodes runtime enums without guessing temporal values`() {
        val wrapper = RecordingWrapper(updateResult = 1, batchResult = intArrayOf(1, 1))
        val unchangedTemporal = LocalDateTime.of(2026, 7, 21, 10, 11, 12)

        with(SqlExecutor) {
            assertEquals(
                1,
                wrapper.execute(
                    "UPDATE user SET status = :status, changed_at = :changedAt WHERE id = :id",
                    mapOf("status" to RawStatus.ACTIVE, "changedAt" to unchangedTemporal, "id" to 1)
                )
            )
            assertContentEquals(
                intArrayOf(1, 1),
                wrapper.batchExecute(
                    "UPDATE user SET status = :status WHERE id = :id",
                    arrayOf(
                        mapOf("status" to RawStatus.ACTIVE, "id" to 1),
                        mapOf("status" to RawStatus.BLOCKED, "id" to 2)
                    )
                )
            )
        }

        assertEquals(
            mapOf("status" to "ACTIVE", "changedAt" to unchangedTemporal, "id" to 1),
            wrapper.actions.single().paramMap
        )
        assertEquals(
            listOf(
                mapOf("status" to "ACTIVE", "id" to 1),
                mapOf("status" to "BLOCKED", "id" to 2)
            ),
            wrapper.batchActions.single().paramMapArr?.toList()
        )
    }

    @Test
    fun `raw sql batch codec failures retain row index and parameter name`() {
        val wrapper = RecordingWrapper()
        val registration = Kronos.registerValueCodec(
            valueCodec(
                supports = { value, context ->
                    context.direction == ValueCodecDirection.ENCODE &&
                        context.origin == ValueCodecOrigin.PARAMETER &&
                        value is RawStatus
                },
                convert = { value, _ ->
                    val status = value as RawStatus
                    check(status != RawStatus.BLOCKED) { "blocked status" }
                    status.name
                }
            )
        )

        try {
            val failure = assertFailsWith<ValueMappingException> {
                with(SqlExecutor) {
                    wrapper.batchExecute(
                        "UPDATE user SET status = :status WHERE id = :id",
                        arrayOf(
                            mapOf("status" to RawStatus.ACTIVE, "id" to 1),
                            mapOf("status" to RawStatus.BLOCKED, "id" to 2)
                        )
                    )
                }
            }

            assertEquals(1, failure.batchIndex)
            assertEquals("status", failure.valueName)
            assertEquals(typeOf<Any>(), failure.targetType)
        } finally {
            registration.close()
        }
    }

    @Test
    fun `clearing a prepared action still completes inside the transaction`() {
        val wrapper = RecordingWrapper()
        val task = KronosAtomicActionTask("discard").toKronosActionTask()
            .doBeforeExecute { atomicTasks.clear() }
            .doAfterExecute { wrapper.recordTransactionProbe("empty") }

        assertEquals(KronosOperationResult(), task.execute(wrapper))
        assertEquals(listOf(TransactionProbe("empty", true)), wrapper.transactionProbes)
    }

    /**
     * The wrapper fills the original task while the logger retains its atomic result.
     * Completion hooks can mutate the aggregate without leaking those changes into
     * either object, even when preparation provides the only statement.
     */
    @Test
    fun `single prepared insert isolates the hook result and preserves generated keys`() {
        val wrapper = object : RecordingWrapper() {
            override fun update(task: KAtomicActionTask): Int {
                task.generatedKeys.add(42L)
                task.lastInsertId = 42L
                task.stash["driver"] = "key"
                return super.update(task)
            }
        }
        val insert = KronosAtomicActionTask("insert", operationType = KOperationType.INSERT)
        val task = KronosActionTask().doBeforeExecute { atomicTasks.add(insert) }.doAfterExecute {
            wrapper.recordTransactionProbe("complete")
            stash["hook"] = lastInsertId
        }

        // Capture only this action. Restore the process-wide logger even if a hook throws.
        val previous = handleLogResult
        lateinit var logged: KronosOperationResult
        handleLogResult = { action, result, query ->
            if (action === insert) logged = result as KronosOperationResult else previous(action, result, query)
        }
        val result = try {
            task.execute(wrapper)
        } finally {
            handleLogResult = previous
        }

        assertSame(insert, wrapper.actions.single())
        assertEquals(42L, insert.generatedKeys.single())
        assertEquals(KronosOperationResult(1, 42L), result)
        assertNotSame(logged, result)
        assertEquals(mapOf<String, Any?>("driver" to "key"), logged.stash)
        assertEquals(logged.stash, insert.stash)
        assertEquals(mapOf<String, Any?>("driver" to "key", "hook" to 42L), result.stash)
        assertEquals(listOf(TransactionProbe("action:insert", true), TransactionProbe("complete", true)),
            wrapper.transactionProbes)
    }

    /** Later typed nulls contribute their hints without overwriting the first row or conflicting hints. */
    @Test
    fun `adjacent writes merge later null hints and isolate incompatible types`() {
        val sql = "update users set name = :name"
        val first = KronosAtomicActionTask(sql, mapOf("name" to "Ana"))
        val second = KronosAtomicActionTask(sql, mapOf("name" to null),
            stash = JdbcParameterTypeHints.stashFor(mapOf("name" to java.sql.Types.VARCHAR)))
        val third = second.copy(stash = JdbcParameterTypeHints.stashFor(mapOf("name" to java.sql.Types.DATE)))
        val groups = listOf(first, second, third).adjacentActions()
        assertEquals(2, groups.size)
        assertEquals(java.sql.Types.VARCHAR, JdbcParameterTypeHints.from(groups.first().stash)["name"])
        assertEquals(true, groups.last() === third)
        assertEquals(true, first.stash.isEmpty())
    }

    /**
     * A repeated statement after an intervening update must run separately.
     * Its key and stash replace the batch output while all row counts accumulate.
     */
    @Test
    fun `only adjacent statements batch and final action supplies output`() {
        val wrapper = RecordingWrapper(batchResult = intArrayOf(2, 3))
        val last = KronosAtomicActionTask("a", lastInsertId = 9L, stash = mutableMapOf("end" to true))
        val result = listOf(
            KronosAtomicActionTask("a", stash = mutableMapOf("start" to true)),
            KronosAtomicActionTask("a", stash = mutableMapOf("start" to true)),
            KronosAtomicActionTask("b"),
            last
        ).toKronosActionTask().execute(wrapper)

        assertEquals(KronosOperationResult(7, 9L), result)
        assertEquals(mapOf<String, Any?>("end" to true), result.stash)
        assertEquals(listOf(TransactionProbe("batch:a:2", true), TransactionProbe("action:b", true),
            TransactionProbe("action:a", true)), wrapper.transactionProbes)
    }

    /**
     * Preparation turns one insert into a batch. Both the preparation query
     * and the completion audit must share its transaction.
     */
    @Test
    fun `action task executes before main and after hooks in one transaction boundary`() {
        val wrapper = RecordingWrapper(batchResult = intArrayOf(1, 1))
        val insertUserSql = "INSERT INTO user (id, name) VALUES (:id, :name)"
        val task = KronosActionTask().also {
            it.atomicTasks += KronosAtomicActionTask(
                sql = insertUserSql,
                paramMap = mapOf("id" to 1, "name" to "alpha"),
                operationType = KOperationType.INSERT
            )
        }

        task.doBeforeExecute { dataSource ->
            dataSource.first(
                KronosAtomicQueryTask(
                    sql = "SELECT id FROM user WHERE email = :email",
                    paramMap = mapOf("email" to "alpha@example.com"),
                    targetType = typeOf<Map<String, Any?>?>()
                )
            )
            atomicTasks += KronosAtomicActionTask(
                sql = insertUserSql,
                paramMap = mapOf("id" to 2, "name" to "beta"),
                operationType = KOperationType.INSERT
            )
        }.doAfterExecute { dataSource ->
            (dataSource as RecordingWrapper).recordTransactionProbe("after hook")
            dataSource.update(
                KronosAtomicActionTask(
                    sql = "INSERT INTO user_audit (user_id) VALUES (:user_id)",
                    paramMap = mapOf("user_id" to 2),
                    operationType = KOperationType.INSERT
                )
            )
        }

        val result = task.execute(wrapper)

        assertEquals(2, result.affectedRows)
        assertEquals(
            listOf(
                TransactionProbe("query:SELECT id FROM user WHERE email = :email", true),
                TransactionProbe("batch:INSERT INTO user (id, name) VALUES (:id, :name):2", true),
                TransactionProbe("after hook", true),
                TransactionProbe("action:INSERT INTO user_audit (user_id) VALUES (:user_id)", true)
            ),
            wrapper.transactionProbes
        )
    }

    private data class QueryTaskShape(val sql: String, val params: Map<String, Any?>, val targetType: KType)
    private data class ActionTaskShape(val sql: String, val params: Map<String, Any?>, val operationType: KOperationType)
    private data class BatchTaskShape(
        val sql: String,
        val params: List<Map<String, Any?>>,
        val operationType: KOperationType
    )
    private data class TransactionProbe(val event: String, val inTransaction: Boolean)

    private open class RecordingWrapper(
        private val listResult: List<Map<String, Any?>> = emptyList(),
        private val typedListResult: List<Any?> = emptyList(),
        private val mapResult: Map<String, Any?>? = null,
        private val objectResult: Any? = null,
        private val updateResult: Int = 1,
        private val batchResult: IntArray = intArrayOf(1)
    ) : KronosDataSourceWrapper {
        val queries = mutableListOf<KAtomicQueryTask>()
        val actions = mutableListOf<KAtomicActionTask>()
        val batchActions = mutableListOf<KronosAtomicBatchTask>()
        val transactionProbes = mutableListOf<TransactionProbe>()
        private var inTransaction: Boolean = false
        override val url: String = "jdbc:mysql://localhost:3306/kronos"
        override val userName: String = "kronos"
        override val dbType: DBType = DBType.Mysql

        fun recordTransactionProbe(event: String) {
            transactionProbes += TransactionProbe(event, inTransaction)
        }

        override fun toList(task: KAtomicQueryTask): List<Any?> {
            queries += task
            recordTransactionProbe("query:${task.sql}")
            return if (task.targetType == typeOf<Map<String, Any?>>()) listResult else typedListResult
        }

        override fun first(task: KAtomicQueryTask): Any? {
            queries += task
            recordTransactionProbe("query:${task.sql}")
            return if (task.targetType == typeOf<Map<String, Any?>>() ||
                task.targetType == typeOf<Map<String, Any?>?>()
            ) {
                mapResult
            } else {
                objectResult
            }
        }

        override fun update(task: KAtomicActionTask): Int {
            actions += task
            recordTransactionProbe("action:${task.sql}")
            return updateResult
        }

        override fun batchUpdate(task: KronosAtomicBatchTask): IntArray {
            batchActions += task
            recordTransactionProbe("batch:${task.sql}:${task.paramMapArr?.size ?: 0}")
            return batchResult
        }

        override fun <T> transact(
            isolation: TransactionIsolation?,
            timeout: Int?,
            block: TransactionScope.() -> T
        ): T {
            val wasInTransaction = inTransaction
            inTransaction = true
            return try {
                TransactionScope().block()
            } finally {
                inTransaction = wasInTransaction
            }
        }
    }

    private class RowMappingWrapper(
        private val rows: List<KronosRow> = emptyList()
    ) : RecordingWrapper(), KronosRowMappingDataSourceWrapper {
        val rowMappingTasks = mutableListOf<KAtomicQueryTask>()

        override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> {
            rowMappingTasks += task
            return rows.map(mapper)
        }

        override fun <T> first(
            task: KAtomicQueryTask,
            mapper: (KronosRow) -> T
        ): KronosRowFirstResult<T> {
            rowMappingTasks += task
            val row = rows.firstOrNull() ?: return KronosRowFirstResult.Empty
            return KronosRowFirstResult.Present(mapper(row))
        }
    }

    private class TestKronosRow(
        override val rowNumber: Int,
        private val values: List<Pair<String, Any?>>
    ) : KronosRow() {
        override fun get(position: Int, targetType: KType): Any? =
            values.getOrNull(position - 1)?.second
                ?: throw IllegalArgumentException("No test value at JDBC position $position")

        override fun get(label: String, targetType: KType): Any? =
            values.singleOrNull { it.first == label }?.second
                ?: throw IllegalArgumentException("No test value with label '$label'")
    }
}
