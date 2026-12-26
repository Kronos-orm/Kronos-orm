/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.database

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.FrozenParameterNames
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.enums.DBType
import com.kotlinorm.exceptions.InvalidDataAccessApiUsageException
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalKronosApi::class)
class SingleBindingLayoutTest {
    private val source = object : KronosDataSourceWrapper by NoneDataSourceWrapper {
        override val dbType = DBType.H2
        override val sqlDialect = SqlDialect.H2
    }
    private val column = SqlExpr.Column("s", "id")
    private val slot = SqlParameter.SlotRef("single_in", 0)
    private val query = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(column)),
        from = listOf(SqlTable.Ident("single_binding", SqlTableAlias("s")))
    )

    private fun RenderedSql.task() = KronosAtomicQueryTask(
        sql, parameters, targetType = typeOf<Int>(), listParameterOccurrences = listParameterOccurrences
    )

    private fun membership(key: SqlParameter): SqlQuery.Select {
        val operand = SqlInRightOperand.Values(listOf(SqlExpr.Parameter(key, expandAsList = true)))
        return query.copy(where = SqlExpr.In(column, operand))
    }

    private fun task(ids: Any): KronosAtomicQueryTask {
        val slots = SqlSlotBindings().apply { bind(slot, SqlSlotBinding(ids, null)) }
        return membership(slot).renderForCore(source, emptyMap(), slotBindings = slots).task()
    }

    /**
     * The lexical cache may be reused for a different list width while the first
     * request waits for a database connection. Its SQL, hints and current values
     * must stay aligned. JDBC owns the returned array and may modify it.
     */
    @Test
    fun alternatingWidthsKeepIndependentValuesAndNullHints() {
        val first = task(listOf(1, null, 3))
        val layout = assertNotNull(NamedParameterUtils.jdbcLayout(first))
        val second = task(intArrayOf(7, 8, 9))
        assertSame(layout, NamedParameterUtils.jdbcLayout(second))
        val third = task(listOf(4))
        val narrow = assertNotNull(NamedParameterUtils.jdbcLayout(third))
        assertEquals(first.parsed().jdbcSql, layout.jdbcSql)
        assertEquals(first.parsed().jdbcNamesForExecution(), layout.names)
        assertEquals(third.parsed().jdbcSql, narrow.jdbcSql)
        assertEquals(1, narrow.names.size)
        layout.values(first.paramMap)[0] = 999
        assertEquals(listOf<Any?>(1, null, 3), layout.values(first.paramMap).toList())
        assertEquals(listOf<Any?>(7, 8, 9), layout.values(second.paramMap).toList())
        assertEquals(4, narrow.values(third.paramMap).single())
    }

    /**
     * Vary cardinality without changing the lexical query. A second active width
     * must keep its own hints and values. Larger uncached lists still render the
     * exact sequence and the following predicate must remain intact.
     */
    @Test
    fun alternateExpansionPlansReuseOnlyImmutableLayout() {
        fun expanded(width: Int) = task(IntArray(width) { it }).let {
            it.copy(sql = it.sql + " AND 2 = 2")
        }
        val first = expanded(6)
        val layout = assertNotNull(NamedParameterUtils.jdbcLayout(first))
        val narrow = assertNotNull(NamedParameterUtils.jdbcLayout(expanded(2)))
        assertSame(layout, NamedParameterUtils.jdbcLayout(expanded(6)))
        assertSame(narrow, NamedParameterUtils.jdbcLayout(expanded(2)))
        for (width in listOf(1, 12, 256, 257, 3)) {
            val row = expanded(width)
            val active = assertNotNull(NamedParameterUtils.jdbcLayout(row))
            val markers = List(width) { "?" }.joinToString(", ")
            assertEquals(row.sql.replace(":" + active.names.first(), markers), active.jdbcSql)
            assertEquals(List(width) { layout.names.first() }, active.names)
            assertEquals(List<Any?>(width) { it }, active.values(row.paramMap).toList())
        }
    }

    /** An edited public vector must be rechecked even if the very same instance matched earlier. */
    @Test
    fun onlyParserOwnedOrdersCanSkipASecondComparison() {
        val names = mutableListOf("left", "right")
        val frozen = FrozenParameterNames(names)
        val order = UniqueParameterOrder(names.toList(), mapOf("left" to 0, "right" to 1))
        assertTrue(order.matchesOrder(frozen))
        assertTrue(order.matchesOrder(names))
        names.reverse()
        assertFalse(order.matchesOrder(names))
        assertFalse(order.matchesOrder(FrozenParameterNames(names)))
        assertTrue(order.matchesOrder(frozen))
        assertEquals(listOf("left", "right"), frozen)
    }

    /**
     * A list edit before checkout determines the new SQL width. Later edits can
     * replace the source with a one-shot iterable, but can never change that width.
     */
    @Test
    fun namedInputIsBoundLazilyAndShapeIsValidatedAtExecution() {
        val statement = membership(SqlParameter.Named("ids"))
        statement.renderForCore(source, mapOf("ids" to listOf(0)))
        val row = statement.renderForCore(source, mapOf("ids" to listOf(1, 2))).task()
        val ids = row.paramMap.getValue("ids") as MutableList<*>
        ids.removeAt(0)
        val layout = assertNotNull(NamedParameterUtils.jdbcLayout(row))
        assertEquals(listOf("ids"), layout.names)
        assertEquals(2, layout.values(row.paramMap).single())
        val map = row.paramMap as MutableMap<String, Any?>
        var reads = 0
        map["ids"] = Iterable {
            check(++reads == 1)
            listOf(5).iterator()
        }
        assertEquals(5, layout.values(map).single())
        assertEquals(1, reads)
        map["ids"] = intArrayOf(6, 7)
        assertFailsWith<InvalidDataAccessApiUsageException> { layout.values(map) }
        map["ids"] = emptyList<Int>()
        assertFailsWith<InvalidDataAccessApiUsageException> { layout.values(map) }
        assertNull(NamedParameterUtils.jdbcLayout(row))
        assertFailsWith<InvalidDataAccessApiUsageException> { row.parsed() }
    }

    /** Hooks may replace any individual component of the task before checkout. */
    @Test
    fun changedStructureFallsBackWithoutTouchingUserCode() {
        val row = task(listOf(2, 3))
        val name = assertNotNull(NamedParameterUtils.jdbcLayout(row)).names.first()
        val rewritten = row.copy(sql = "SELECT :$name, :$name")
        assertNull(NamedParameterUtils.jdbcLayout(rewritten))
        assertNull(NamedParameterUtils.jdbcLayout(row.copy(sql = "SELECT :other")))
        val foreignMarkers = object : AbstractSet<Int>() {
            override val size: Int get() = error("Must not size a user marker set")
            override fun iterator(): Iterator<Int> = error("Must not inspect a user marker set")
        }
        assertNull(NamedParameterUtils.jdbcLayout(row.copy(listParameterOccurrences = foreignMarkers)))
        val original = row.paramMap.getValue(name) as MutableList<*>
        original.clear()
        assertNull(NamedParameterUtils.jdbcLayout(row))
        assertFailsWith<InvalidDataAccessApiUsageException> { row.parsed() }
    }

    /** A prepared render can contain arbitrary, one-shot input rather than a converted list. */
    @Test
    fun preparedIterableIsReadOnceByTheRegularParser() {
        val statement = membership(SqlParameter.Named("prepared"))
        statement.renderForCore(source, mapOf("prepared" to listOf(0)))
        var reads = 0
        val ids = Iterable {
            check(++reads == 1)
            listOf(4, null, 8).iterator()
        }
        val row = statement.renderPreparedForCore(source, mapOf("prepared" to ids)).task()
        assertNull(NamedParameterUtils.jdbcLayout(row))
        assertEquals(0, reads)
        val parsed = row.parsed()
        assertEquals(listOf<Any?>(4, null, 8), parsed.jdbcValuesForExecution().toList())
        assertEquals(listOf("prepared", "prepared", "prepared"), parsed.jdbcNamesForExecution())
        assertEquals(1, reads)
    }

    /** A single scalar may be an array or null. Neither denotes the map's internal state. */
    @Test
    fun arrayValuedScalarAndNullKeepLiveMapSemantics() {
        val scalar = SqlExpr.Parameter(SqlParameter.Named("value"))
        val statement = query.copy(where = SqlExpr.In(column, SqlInRightOperand.Values(listOf(scalar))))
        statement.renderPreparedForCore(source, mapOf("value" to 1))
        val array = arrayOf(1, 2)
        val row = statement.renderPreparedForCore(source, mapOf("value" to array)).task()
        val layout = assertNotNull(NamedParameterUtils.jdbcLayout(row))
        assertSame(array, layout.values(row.paramMap).single())
        val live = row.paramMap as MutableMap<String, Any?>
        assertSame(array, live.entries.single().setValue(null))
        assertTrue(live.containsKey("value"))
        assertNull(layout.values(live).single())
        live.clear()
        assertTrue(live.isEmpty())
    }
}
