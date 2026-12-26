/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.beans.parser

import com.kotlinorm.beans.parser.NamedParameterUtils.DialectBindings
import com.kotlinorm.beans.parser.NamedParameterUtils.dialectLayout
import com.kotlinorm.beans.parser.NamedParameterUtils.groupingLayout
import com.kotlinorm.beans.parser.NamedParameterUtils.parseBatch
import com.kotlinorm.beans.parser.NamedParameterUtils.parseSqlStatement
import com.kotlinorm.syntax.render.SqlDialect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DialectBindingLayoutTest {
    /** Hooks may replace SQL or parameters between rendering and checkout. Never reuse stale offsets. */
    @Test
    fun editedBatchSqlDiscardsOriginalCommentOffsets() {
        val sql = "select id from users # :ignored\r\nwhere id in (:ids)"
        val layout = assertNotNull(dialectLayout(sql, SqlDialect.MySql))
        val values = linkedMapOf<String, Any?>("ids" to intArrayOf(3, 5), "tenant" to 7)
        val row = DialectBindings(sql, layout, values)
        assertEquals<Map<String, Any?>>(values, row)
        assertEquals(values.hashCode(), row.hashCode())
        assertEquals(values.toString(), row.toString())
        val original = parseBatch(sql, arrayOf(row), setOf(0)).single()
        assertEquals("select id from users # :ignored\r\nwhere id in (?, ?)", original.jdbcSql)
        assertEquals(listOf(3, 5), original.jdbcValuesForExecution().toList())

        row["ids"] = listOf(17)
        val edited = "select id from users where tenant = :tenant and id in (:ids)"
        val other = mapOf("tenant" to 8, "ids" to listOf(2, 4))
        val batch = parseBatch(edited, arrayOf(row, other), setOf(1))
        assertEquals(listOf(7, 17), batch.first().jdbcValuesForExecution().toList())
        assertEquals(listOf(8, 2, 4), batch.last().jdbcValuesForExecution().toList())
        assertEquals(listOf("tenant", "ids", "ids"), batch.last().jdbcNamesForExecution())
    }

    /** Two dialects can assign different parameter ordinals to exactly the same SQL text. */
    @Test
    fun dialectSpecificCommentsAreNotStoredInTheCommonSqlCache() {
        val sql = "select :a /* outer /* inner */ :hidden */ , :b"
        val row = mapOf("a" to 1, "b" to 2, "hidden" to 3)
        val ordinary = parseSqlStatement(sql, row)
        assertEquals(listOf(1, 3, 2), ordinary.jdbcValuesForExecution().toList())
        for (dialect in listOf(SqlDialect.PostgreSql, SqlDialect.SqlServer)) {
            val layout = assertNotNull(dialectLayout(sql, dialect))
            val bindings = DialectBindings(sql, layout, row.toMutableMap())
            val parsed = parseSqlStatement(sql, bindings)
            assertEquals(listOf(1, 2), parsed.jdbcValuesForExecution().toList())
            assertEquals(listOf("a", "b"), parsed.jdbcNamesForExecution())
        }
        assertNull(dialectLayout(sql, SqlDialect.MySql))
        assertEquals(ordinary.jdbcSql, parseSqlStatement(sql, row).jdbcSql)
    }

    /** A quote escaped in an E-string must not expose a fictitious binding to PostgreSQL. */
    @Test
    fun escapedLiteralDoesNotShiftListPosition() {
        val sql = "select E'it\\'s :literal' where id in (:ids)"
        val layout = assertNotNull(dialectLayout(sql, SqlDialect.PostgreSql))
        val row = DialectBindings(sql, layout, mutableMapOf("ids" to listOf(8, null)))
        val parsed = assertNotNull(groupingLayout(sql, row, setOf(0)))
        assertEquals("select E'it\\'s :literal' where id in (?, ?)", parsed.jdbcSql)
        assertEquals(listOf(8, null), parsed.jdbcValuesForExecution().toList())
        assertEquals(listOf("ids", "ids"), parsed.jdbcNamesForExecution())
    }

    /** Group planning must leave a nested stream available to the actual execution. */
    @Test
    fun groupingDoesNotConsumeOneShotNestedLists() {
        var reads = 0
        val values = Iterable {
            check(++reads == 1)
            listOf(1, 2).iterator()
        }
        val sql = "delete from users where id in (:scope.ids)"
        val row = mapOf("scope" to mapOf("ids" to values))
        assertNull(groupingLayout(sql, row, setOf(0)))
        assertEquals(0, reads)
        val parsed = parseSqlStatement(sql, row, setOf(0))
        assertEquals(listOf(1, 2), parsed.jdbcValuesForExecution().toList())
        assertEquals(listOf("scope.ids", "scope.ids"), parsed.jdbcNamesForExecution())
        assertEquals(1, reads)
    }

    /** The single-list path must preserve the primitive width and return writable JDBC storage. */
    @Test
    fun standaloneArrayBindingsRetainBoxedWidthsAndOwnTheirValues() {
        assertListValues(byteArrayOf(2, 3), listOf(2.toByte(), 3.toByte()))
        assertListValues(shortArrayOf(2, 3), listOf(2.toShort(), 3.toShort()))
        assertListValues(floatArrayOf(2.5f, 3f), listOf(2.5f, 3f))
        assertListValues(doubleArrayOf(2.5, 3.0), listOf(2.5, 3.0))
        assertListValues(charArrayOf('a', 'b'), listOf('a', 'b'))
        assertListValues(booleanArrayOf(false, true), listOf(false, true))
        val typed = arrayOf("alpha", "beta")
        assertListValues(typed, typed.toList())
        assertEquals("alpha", typed.first())
    }

    private fun assertListValues(input: Any, expected: List<Any?>) {
        val parsed = parseSqlStatement("select id from sample where id in (:ids)", mapOf("ids" to input), setOf(0))
        val values = parsed.jdbcValuesForExecution()
        assertEquals(expected, values.toList())
        assertEquals(listOf("ids", "ids"), parsed.jdbcNamesForExecution())
        values[0] = Any()
    }
}
