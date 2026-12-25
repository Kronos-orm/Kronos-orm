/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.KronosAtomicBatchTask
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.reflect.typeOf

class KronosArgumentsTest {
    /** Verify that missing hints cannot inherit the preceding temporal column's SQL type. */
    @Test
    fun `null binding uses jdbc type hints when present and generic null otherwise`() {
        val bindings = mutableListOf<NullBinding>()
        val statement = recordingStatement(bindings)
        val context = KronosStatementContext(
            originalSql = "INSERT INTO events VALUES (:localDate, :localTime, :localDateTime, :rawValue)",
            jdbcSql = "INSERT INTO events VALUES (?, ?, ?, ?)",
            params = listOf(null, null, null, null),
            parameterNames = listOf("localDate", "localTime", "localDateTime", "rawValue"),
            operationType = KOperationType.INSERT,
            dbType = DBType.Mssql,
            databaseProductName = "Microsoft SQL Server",
            config = KronosJdbcConfig(DBType.Mssql, "Microsoft SQL Server", "jdbc:sqlserver://localhost", "mssql"),
            stash = JdbcParameterTypeHints.stashFor(
                mapOf(
                    "localDate" to Types.DATE,
                    "localTime" to Types.TIME,
                    "localDateTime" to Types.TIMESTAMP
                )
            )
        )

        KronosArgumentRegistry.defaults().bind(statement, arrayOf(null, null, null, null), context)

        assertEquals(
            listOf(
                NullBinding(1, Types.DATE),
                NullBinding(2, Types.TIME),
                NullBinding(3, Types.TIMESTAMP),
                NullBinding(4, Types.NULL)
            ),
            bindings
        )
    }

    /** Exercise the update path from named action parameters through the MSSQL statement handle. */
    @Test
    fun `jdbc wrapper update binds typed temporal nulls from action task stash`() {
        val bindings = mutableListOf<NullBinding>()
        val statement = recordingStatement(bindings)
        val dataSource = dataSource(statement)
        val sql = "INSERT INTO events VALUES (:localDate, :localTime, :localDateTime, :rawValue)"

        val task = KronosAtomicActionTask(
            sql = sql,
            paramMap = mapOf(
                "localDate" to null,
                "localTime" to null,
                "localDateTime" to null,
                "rawValue" to null
            ),
            operationType = KOperationType.INSERT,
            stash = JdbcParameterTypeHints.stashFor(
                mapOf(
                    "localDate" to Types.DATE,
                    "localTime" to Types.TIME,
                    "localDateTime" to Types.TIMESTAMP
                )
            )
        )

        KronosJdbcWrapper(dataSource, DBType.Mssql).update(task)

        assertEquals(
            listOf(
                NullBinding(1, Types.DATE),
                NullBinding(2, Types.TIME),
                NullBinding(3, Types.TIMESTAMP),
                NullBinding(4, Types.NULL)
            ),
            bindings
        )
    }

    /** Expanded list slots must inherit their base hint without changing the following scalar slot. */
    @Test
    fun `jdbc wrapper query keeps typed null hints for expanded list parameters`() {
        val bindings = mutableListOf<NullBinding>()
        val statement = recordingQueryStatement(bindings)
        val jdbcSql = "SELECT id FROM events WHERE event_date IN (?, ?) AND raw_value = ?"
        val task = KronosAtomicQueryTask(
            sql = "SELECT id FROM events WHERE event_date IN (:eventDates) AND raw_value = :rawValue",
            paramMap = mapOf("eventDates" to listOf(null, null), "rawValue" to null),
            targetType = typeOf<Any?>(),
            stash = JdbcParameterTypeHints.stashFor(mapOf("eventDates" to Types.DATE)),
            listParameterOccurrences = setOf(0)
        )

        KronosJdbcWrapper(statementDataSource(jdbcSql) { statement }, DBType.Mssql).toList(task)

        assertEquals(
            listOf(
                NullBinding(1, Types.DATE),
                NullBinding(2, Types.DATE),
                NullBinding(3, Types.NULL)
            ),
            bindings
        )
    }

    /** Check that an unknown key object survives the driver boundary without numeric coercion. */
    @Test
    fun `generated keys remain raw physical values`() {
        val rawKey = GeneratedKeyPayload("driver-value")
        val statement = generatedKeyStatement(rawKey)
        val task = KronosAtomicActionTask(
            sql = "INSERT INTO events DEFAULT VALUES",
            operationType = KOperationType.INSERT,
            generatedKeyField = Field("id", tableName = "events")
        )

        KronosJdbcWrapper(generatedKeyDataSource(statement), DBType.H2).update(task)

        assertSame(rawKey, task.generatedKeys.single())
        assertEquals(null, task.lastInsertId)
    }

    /** Both Oracle-compatible drivers need the physical identity name at prepare time. */
    @Test
    fun `Oracle-family generated keys request the identity column explicitly`() {
        val generatedColumns = mutableListOf<List<String>>()
        listOf(DBType.Oracle, DBType.DM8).forEach { dbType ->
            val statement = generatedKeyStatement(42L)
            val task = KronosAtomicActionTask(
                sql = "INSERT INTO events DEFAULT VALUES",
                operationType = KOperationType.INSERT,
                generatedKeyField = Field("id", tableName = "events")
            )

            KronosJdbcWrapper(
                generatedKeyDataSource(statement, dbType) { args ->
                    generatedColumns += (args?.getOrNull(1) as? Array<*>)
                        ?.map { it as String }
                        .orEmpty()
                },
                dbType
            ).update(task)

            assertEquals(42L, task.generatedKeys.single())
            assertEquals(42L, task.lastInsertId)
        }
        assertEquals(listOf(listOf("ID"), listOf("ID")), generatedColumns)
    }

    /** Only the instant requires a timestamp conversion. JDBC handles the local date and enum itself. */
    @Test
    fun `binder keeps physical temporal handling but does not encode enum names`() {
        val bindings = mutableListOf<ValueBinding>()
        val statement = proxy(PreparedStatement::class.java) { method, args ->
            when (method.name) {
                "setObject", "setTimestamp" -> {
                    bindings += ValueBinding(method.name, args?.get(0) as Int, args[1])
                    null
                }
                else -> defaultValue(method.returnType)
            }
        }
        val localDate = LocalDate.of(2026, 7, 21)
        val instant = Instant.parse("2026-07-21T01:02:03Z")

        KronosArgumentRegistry.defaults().bind(
            statement,
            arrayOf(ArgumentStatus.READY, localDate, instant),
            statementContext()
        )

        assertEquals(
            listOf(
                ValueBinding("setObject", 1, ArgumentStatus.READY),
                ValueBinding("setObject", 2, localDate),
                ValueBinding("setTimestamp", 3, java.sql.Timestamp.from(instant))
            ),
            bindings
        )
    }

    /**
     * Compare both binding APIs to the exact JDBC calls, not just to each other.
     * Nonstandard numbers and driver objects must keep their original representation,
     * while a JDBC timestamp retains sub-millisecond precision.
     */
    @Test
    fun `direct and deferred binding use the same typed JDBC setters`() {
        val bytes = byteArrayOf(3, 4)
        val timestamp = java.sql.Timestamp.valueOf("2026-01-01 12:34:56.123456789")
        val number = java.util.concurrent.atomic.AtomicInteger(42)
        val vendor = GeneratedKeyPayload("vendor")
        val values = arrayOf<Any?>(
            "text", 'x', true, 1.toByte(), 2.toShort(), 3, 4L, 5f, 6.0, BigDecimal("7.00"),
            BigInteger("9223372036854775808"), bytes, java.sql.Date(1), java.sql.Time(2),
            timestamp, java.util.Date(3), number, vendor, null
        )
        val expected = listOf(
            ValueBinding("setString", 1, "text"), ValueBinding("setString", 2, "x"),
            ValueBinding("setBoolean", 3, true), ValueBinding("setByte", 4, 1.toByte()),
            ValueBinding("setShort", 5, 2.toShort()), ValueBinding("setInt", 6, 3),
            ValueBinding("setLong", 7, 4L), ValueBinding("setFloat", 8, 5f),
            ValueBinding("setDouble", 9, 6.0), ValueBinding("setBigDecimal", 10, BigDecimal("7.00")),
            ValueBinding("setBigDecimal", 11, BigDecimal("9223372036854775808")),
            ValueBinding("setBytes", 12, bytes), ValueBinding("setDate", 13, java.sql.Date(1)),
            ValueBinding("setTime", 14, java.sql.Time(2)), ValueBinding("setTimestamp", 15, timestamp),
            ValueBinding("setTimestamp", 16, java.sql.Timestamp(3)), ValueBinding("setObject", 17, number),
            ValueBinding("setObject", 18, vendor), ValueBinding("setNull", 19, Types.NULL)
        )
        val context = statementContext()
        val registry = context.config.arguments
        val calls = mutableListOf<ValueBinding>()
        val statement = recordingValues(calls)
        registry.bind(statement, values, context)
        assertEquals(expected, calls)
        calls.clear()
        values.forEachIndexed { index, value ->
            registry.argumentFor(value, context).apply(index + 1, statement, context)
        }
        assertEquals(expected, calls)
    }

    /**
     * Snapshot an installed Oracle factory before overriding it from either side.
     * Declining a value must continue through the old order independently per registry.
     */
    @Test
    fun `operation snapshots isolate later registrations in both directions`() {
        val context = statementContext()
        val config = context.config
        OracleJdbcPlugin.customize(config)
        val original = config.arguments
        val copy = config.snapshot().arguments
        val calls = mutableListOf<ValueBinding>()
        val statement = recordingValues(calls)
        original.register(KronosArgumentFactory { value, _ ->
            if (value is Boolean) KronosArgument { i, target, _ -> target.setString(i, "original") } else null
        })
        copy.register(KronosArgumentFactory { value, _ ->
            if (value == null) KronosArgument { i, target, _ -> target.setString(i, "copy") } else null
        })
        // The unconditional default fallback precedes any appended user factory.
        copy.register(KronosArgumentFactory { _, _ -> error("unreachable") }, prepend = false)
        original.bind(statement, arrayOf(true, null), context)
        copy.bind(statement, arrayOf(false, null, ArgumentStatus.READY), context)
        copy.argumentFor(true, context).apply(4, statement, context)
        assertEquals(
            listOf(
                ValueBinding("setString", 1, "original"), ValueBinding("setNull", 2, Types.NULL),
                ValueBinding("setInt", 1, 0), ValueBinding("setString", 2, "copy"),
                ValueBinding("setObject", 3, ArgumentStatus.READY), ValueBinding("setInt", 4, 1)
            ),
            calls
        )
    }

    /** An empty registry has no typed defaults, so its appended factories can claim nulls too. */
    @Test
    fun `empty registry keeps appended order and untyped fallback`() {
        val registry = KronosArgumentRegistry()
        val context = statementContext()
        val calls = mutableListOf<ValueBinding>()
        val statement = recordingValues(calls)
        registry.register(KronosArgumentFactory { value, _ ->
            if (value == null) KronosArgument { i, target, _ -> target.setNull(i, Types.DATE) } else null
        }, prepend = false)
        registry.register(KronosArgumentFactory { value, _ ->
            check(value != null)
            null
        }, prepend = false)
        registry.bind(statement, arrayOf(null, 7), context)
        registry.argumentFor(8, context).apply(3, statement, context)
        assertEquals(
            listOf(
                ValueBinding("setNull", 1, Types.DATE),
                ValueBinding("setObject", 2, 7),
                ValueBinding("setObject", 3, 8)
            ),
            calls
        )
    }

    /**
     * A deferred argument can be reused at different positions on another statement.
     * Exact expanded names take precedence over the base name and malformed entries
     * do not prevent a valid base hint from being used.
     */
    @Test
    fun `deferred null reads the applying context and expanded name`() {
        val registry = KronosArgumentRegistry.defaults()
        val argument = registry.argumentFor(null, statementContext())
        val context = statementContext(
            listOf("v@0", "v@1", "other"),
            mutableMapOf(
                JdbcParameterTypeHints.STASH_KEY to mapOf("v" to Types.DATE, "v@0" to Types.TIME.toLong(), "v@1" to "bad")
            )
        )
        val calls = mutableListOf<NullBinding>()
        val statement = recordingStatement(calls)
        for (position in 1..3) argument.apply(position, statement, context)
        assertEquals(listOf(NullBinding(1, Types.TIME), NullBinding(2, Types.DATE), NullBinding(3, Types.NULL)), calls)
    }

    /** Preserve the original driver exception and stop before binding any subsequent value. */
    @Test
    fun `typed setter failure stops binding immediately`() {
        val failure = java.sql.SQLException("setter failed")
        val statement = proxy(PreparedStatement::class.java) { method, _ ->
            assertEquals("setInt", method.name)
            throw failure
        }
        assertSame(failure, assertFailsWith<java.sql.SQLException> {
            KronosArgumentRegistry.defaults().bind(statement, arrayOf(1, "later"), statementContext())
        })
    }

    /** Capture physical values before a database can coerce them to the column's type. */
    private fun recordingValues(calls: MutableList<ValueBinding>) =
        proxy(PreparedStatement::class.java) { method, args ->
            val parameters = requireNotNull(args)
            calls += ValueBinding(method.name, parameters[0] as Int, parameters[1])
            null
        }

    /** A smaller second IN list would leave stale values on the driver's prepared statement. */
    @Test
    fun `incompatible batch widths fail before preparing any statement`() {
        val source = statementDataSource("DELETE FROM events WHERE id IN (?, ?)") { error("unexpected prepare") }
        val wrapper = KronosJdbcWrapper(source, DBType.Mssql)
        val task = KronosAtomicBatchTask(
            "DELETE FROM events WHERE id IN (:ids)",
            arrayOf(mapOf("ids" to listOf(1, 2)), mapOf("ids" to listOf(3))),
            listParameterOccurrences = setOf(0)
        )
        assertFailsWith<IllegalArgumentException> { wrapper.batchUpdate(task) }
    }

    /**
     * A cascade opens a new handle while the outer batch keeps its original argument order.
     * Reconfigure the wrapper between rows and change the outer task's hint in place.
     * Only the child operation should see the new factory, while only the second batch
     * row should observe the new hint.
     */
    @Test
    fun `nested write sees new registrations without changing an active batch`() {
        val sql = "INSERT INTO events VALUES (:id, :day)"
        val hints = mutableMapOf("day" to Types.DATE)
        val batchCalls = mutableListOf<ValueBinding>()
        val childCalls = mutableListOf<ValueBinding>()
        lateinit var wrapper: KronosJdbcWrapper
        var rows = 0
        val batch = writeStatement(batchCalls) {
            if (++rows == 1) {
                hints["day"] = Types.TIME
                wrapper.config.arguments.register(KronosArgumentFactory { value, _ ->
                    if (value is Int) KronosArgument { i, target, _ -> target.setString(i, value.toString()) } else null
                })
                val child = KronosAtomicActionTask(sql, mapOf("id" to 3, "day" to null), KOperationType.INSERT)
                assertEquals(1, wrapper.update(child))
            }
        }
        val statements = ArrayDeque(listOf(batch, writeStatement(childCalls)))
        val source = statementDataSource("INSERT INTO events VALUES (?, ?)") { statements.removeFirst() }
        wrapper = KronosJdbcWrapper(source, DBType.Mssql)
        val task = KronosAtomicBatchTask(
            sql, arrayOf(mapOf("id" to 1, "day" to null), mapOf("id" to 2, "day" to null)),
            KOperationType.INSERT, stash = JdbcParameterTypeHints.stashFor(hints)
        )
        assertEquals(listOf(1, 1), wrapper.batchUpdate(task).toList())
        assertEquals(2, rows)
        assertEquals(
            listOf(
                ValueBinding("setInt", 1, 1), ValueBinding("setNull", 2, Types.DATE),
                ValueBinding("setInt", 1, 2), ValueBinding("setNull", 2, Types.TIME)
            ),
            batchCalls
        )
        assertEquals(listOf(ValueBinding("setString", 1, "3"), ValueBinding("setNull", 2, Types.NULL)), childCalls)
    }

    /** Record the two-column insert at the driver boundary and let the first addBatch trigger a child write. */
    private fun writeStatement(calls: MutableList<ValueBinding>, addRow: () -> Unit = {}): PreparedStatement =
        proxy(PreparedStatement::class.java) { method, args ->
            when (method.name) {
                "setInt", "setString", "setNull" -> {
                    val parameters = requireNotNull(args)
                    calls += ValueBinding(method.name, parameters[0] as Int, parameters[1])
                    null
                }
                "addBatch" -> addRow()
                "executeBatch" -> intArrayOf(1, 1)
                "executeUpdate" -> 1
                else -> defaultValue(method.returnType)
            }
        }

    /**
     * Handles retain installed strategies by identity but own all mutable settings.
     * Check both mutation directions including replacing whole settings and mutating
     * an existing plugin list, which must continue to support iterator removal.
     */
    @Test
    fun `snapshot copies settings and plugin names while retaining strategy identities`() {
        val config = statementContext().config
        config.warningPolicy = KronosSqlWarningPolicy.THROW
        config.statement = KronosStatementSettings(8, 40, 2, true, false, true)
        config.resultSet = KronosResultSetSettings(
            ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_UPDATABLE, ResultSet.HOLD_CURSORS_OVER_COMMIT
        )
        config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.READ_FIRST
        config.loadedPlugins.addAll(listOf("dialect", "custom"))
        val copy = config.snapshot()
        assertSame(config.exceptionTranslator, copy.exceptionTranslator)
        assertEquals(config.statement, copy.statement)
        assertEquals(config.resultSet, copy.resultSet)
        assertNotSame(config.arguments, copy.arguments)
        assertNotSame(config.columnMappers, copy.columnMappers)
        config.statement.fetchSize = 100
        config.loadedPlugins.add("later")
        copy.resultSet.holdability = null
        copy.loadedPlugins.iterator().apply {
            next()
            remove()
        }
        config.warningPolicy = KronosSqlWarningPolicy.IGNORE
        config.oracleLongColumnStrategy = KronosOracleLongColumnStrategy.DISABLED
        assertEquals(8, copy.statement.fetchSize)
        assertEquals(ResultSet.HOLD_CURSORS_OVER_COMMIT, config.resultSet.holdability)
        assertEquals(listOf("dialect", "custom", "later"), config.loadedPlugins)
        assertEquals(listOf("custom"), copy.loadedPlugins)
        assertEquals(KronosSqlWarningPolicy.THROW, copy.warningPolicy)
        assertEquals(KronosOracleLongColumnStrategy.READ_FIRST, copy.oracleLongColumnStrategy)
    }

    /** A sorted map of unrelated metadata must not be queried with incompatible string keys. */
    @Test
    fun `non string null hints are ignored`() {
        val stash = mutableMapOf<String, Any?>(JdbcParameterTypeHints.STASH_KEY to sortedMapOf(1 to Types.TIMESTAMP))
        val calls = mutableListOf<NullBinding>()
        val context = statementContext(listOf("v"), stash)
        KronosArgumentRegistry.defaults().bind(recordingStatement(calls), arrayOf(null), context)
        assertEquals(listOf(NullBinding(1, Types.NULL)), calls)
    }

    private data class NullBinding(val position: Int, val sqlType: Int)

    private data class ValueBinding(val method: String, val position: Int, val value: Any?)

    /** Build a neutral H2 context with optional names and task metadata for nullable bindings. */
    private fun statementContext(
        names: List<String> = emptyList(),
        stash: MutableMap<String, Any?>? = null
    ) = KronosStatementContext(
        originalSql = "INSERT INTO events VALUES (?, ?, ?)",
        jdbcSql = "INSERT INTO events VALUES (?, ?, ?)",
        params = List(names.size) { null },
        parameterNames = names,
        stash = stash,
        operationType = KOperationType.INSERT,
        dbType = DBType.H2,
        databaseProductName = "H2",
        config = KronosJdbcConfig(DBType.H2, "H2", "jdbc:h2:mem:test", "H2")
    )

    private fun dataSource(statement: PreparedStatement): DataSource =
        statementDataSource("INSERT INTO events VALUES (?, ?, ?, ?)") { statement }

    /** Capture null setter positions while keeping the update count independent of the bindings. */
    private fun recordingStatement(bindings: MutableList<NullBinding>): PreparedStatement =
        proxy(PreparedStatement::class.java) { method, args ->
            when (method.name) {
                "setNull" -> {
                    bindings += NullBinding(args?.get(0) as Int, args[1] as Int)
                    null
                }
                "executeUpdate" -> 1
                else -> defaultValue(method.returnType)
            }
        }

    /** Return an empty result set so the query verifies parameter expansion without mapping rows. */
    private fun recordingQueryStatement(bindings: MutableList<NullBinding>): PreparedStatement {
        val emptyResultSet = proxy(ResultSet::class.java) { method, _ ->
            when (method.name) {
                "next" -> false
                else -> defaultValue(method.returnType)
            }
        }
        return proxy(PreparedStatement::class.java) { method, args ->
            when (method.name) {
                "setNull" -> {
                    bindings += NullBinding(args?.get(0) as Int, args[1] as Int)
                    null
                }
                "executeQuery" -> emptyResultSet
                else -> defaultValue(method.returnType)
            }
        }
    }

    /**
     * Check SQL shape at prepare time and issue a separate statement for each nested write.
     * A bad expansion should fail before the mock can accept values at the wrong positions.
     */
    private fun statementDataSource(expectedSql: String, prepare: () -> PreparedStatement): DataSource {
        val metadata = proxy(DatabaseMetaData::class.java) { method, _ ->
            when (method.name) {
                "getDatabaseProductName" -> "Microsoft SQL Server"
                "getURL" -> "jdbc:sqlserver://localhost"
                "getUserName" -> "sa"
                "getDriverName" -> "mssql"
                else -> defaultValue(method.returnType)
            }
        }
        val connection = proxy(Connection::class.java) { method, args ->
            when (method.name) {
                "getMetaData" -> metadata
                "prepareStatement" -> if (args?.firstOrNull() == expectedSql) prepare() else {
                    error("Unexpected SQL: ${args?.firstOrNull()}")
                }
                else -> defaultValue(method.returnType)
            }
        }
        return proxy(DataSource::class.java) { method, _ ->
            when (method.name) {
                "getConnection" -> connection
                else -> defaultValue(method.returnType)
            }
        }
    }

    /** Expose exactly one raw generated key at JDBC column one after an update. */
    private fun generatedKeyStatement(rawKey: Any): PreparedStatement {
        var nextCall = 0
        val keys = proxy(ResultSet::class.java) { method, args ->
            when (method.name) {
                "next" -> nextCall++ == 0
                "getObject" -> if (args?.firstOrNull() == 1) rawKey else null
                else -> defaultValue(method.returnType)
            }
        }
        return proxy(PreparedStatement::class.java) { method, _ ->
            when (method.name) {
                "executeUpdate" -> 1
                "getGeneratedKeys" -> keys
                else -> defaultValue(method.returnType)
            }
        }
    }

    /** Report matching driver metadata and expose the selected prepareStatement overload to the test. */
    private fun generatedKeyDataSource(
        statement: PreparedStatement,
        dbType: DBType = DBType.H2,
        onPrepare: (Array<Any?>?) -> Unit = {}
    ): DataSource {
        val (productName, jdbcUrl) = when (dbType) {
            DBType.Oracle -> "Oracle" to "jdbc:oracle:thin:@localhost:1521/FREEPDB1"
            DBType.DM8 -> "DM DBMS" to "jdbc:dm://localhost:5237"
            else -> "H2" to "jdbc:h2:mem:generated-keys"
        }
        val metadata = proxy(DatabaseMetaData::class.java) { method, _ ->
            when (method.name) {
                "getDatabaseProductName" -> productName
                "getURL" -> jdbcUrl
                "getUserName" -> "sa"
                "getDriverName" -> productName
                else -> defaultValue(method.returnType)
            }
        }
        val connection = proxy(Connection::class.java) { method, args ->
            when (method.name) {
                "getMetaData" -> metadata
                "prepareStatement" -> statement.also { onPrepare(args) }
                else -> defaultValue(method.returnType)
            }
        }
        return proxy(DataSource::class.java) { method, _ ->
            when (method.name) {
                "getConnection" -> connection
                else -> defaultValue(method.returnType)
            }
        }
    }

    /** Give all mock JDBC interfaces consistent identity semantics and dispatch only JDBC operations. */
    private fun <T> proxy(type: Class<T>, handler: (Method, Array<Any?>?) -> Any?): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when {
                method.declaringClass == Any::class.java && method.name == "toString" -> "${type.simpleName}Proxy"
                method.declaringClass == Any::class.java && method.name == "hashCode" -> 0
                method.declaringClass == Any::class.java && method.name == "equals" -> false
                else -> handler(method, args)
            }
        } as T
    }

    /** Supply JVM primitive defaults for JDBC methods unrelated to the scenario under test. */
    private fun defaultValue(type: Class<*>): Any? =
        when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Character.TYPE -> 0.toChar()
            java.lang.Void.TYPE -> null
            else -> null
        }
}

private enum class ArgumentStatus {
    READY
}

private data class GeneratedKeyPayload(val value: String)
