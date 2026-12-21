package com.kotlinorm.beans.parser

import com.kotlinorm.beans.parser.NamedParameterUtils.parseSqlStatement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class NamedParameterArrayTest {
    @Test
    fun primitiveArrayNamesStayAlignedWithJdbcValues() {
        assertExpanded(shortArrayOf(1, 2), listOf(1.toShort(), 2.toShort()))
        assertExpanded(byteArrayOf(-1, 2), listOf((-1).toByte(), 2.toByte()))
        assertExpanded(charArrayOf('α', 'β'), listOf('α', 'β'))
        assertExpanded(doubleArrayOf(1.5, 2.5), listOf(1.5, 2.5))
        assertExpanded(floatArrayOf(1.5f, 2.5f), listOf(1.5f, 2.5f))
        assertExpanded(booleanArrayOf(true, false), listOf(true, false))
    }

    private fun assertExpanded(values: Any, expected: List<Any?>) {
        val parsed = parseSqlStatement(
            "select :v where id in (:v)", mapOf("v" to values), listParameterOccurrences = setOf(1)
        )
        assertEquals("select ? where id in (?, ?)", parsed.jdbcSql)
        assertEquals(listOf("v", "v", "v"), parsed.jdbcParameterNames)
        assertSame(values, parsed.jdbcParamList.first())
        assertEquals(expected, parsed.jdbcParamList.drop(1))
    }

    @Test
    fun primitiveArraysCanBeIndexedThroughNestedMapPaths() {
        assertIndexed(shortArrayOf(10, 20), 20.toShort())
        assertIndexed(byteArrayOf(10, 20), 20.toByte())
        assertIndexed(doubleArrayOf(0.1, 0.2), 0.2)
        assertIndexed(floatArrayOf(0.1f, 0.2f), 0.2f)
        assertIndexed(booleanArrayOf(true, false), false)
    }

    private fun assertIndexed(values: Any, second: Any) {
        val parsed = parseSqlStatement(
            "select :row.ids[1], :row.ids[9], :row.ids.missing, :missing.ids[1]",
            mapOf("row" to mapOf("ids" to values))
        )
        assertEquals("select ?, ?, ?, ?", parsed.jdbcSql)
        assertEquals(listOf(second, null, null, null), parsed.jdbcParamList.toList())
    }

    @Test
    fun explicitScalarAndNullOccurrencesKeepOneSlotEach() {
        val parsed = parseSqlStatement(
            "select :a, :b", mapOf("a" to 3, "b" to null), listParameterOccurrences = setOf(0, 1)
        )
        assertEquals(listOf("a", "b"), parsed.jdbcParameterNames)
        assertEquals(listOf<Any?>(3, null), parsed.jdbcParamList.toList())
    }
}
