/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.beans.dsl

import com.kotlinorm.beans.dsl.KTableForCondition.Companion.afterFilter
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConditionBindingBoundaryTest : MysqlTestBase() {
    private val field = Field("entry_id", "entry", tableName = "ledger")
    private val route = SourceBinding(
        tableName = "archive", alias = "history", dynamicTableNames = setOf("ledger"),
        sourceColumnNames = setOf("entry_id"), derived = true,
        derivedOutputNamesByColumn = mapOf("entry_id" to "oldKey")
    )

    @Test
    fun repeatedComparisonRevalidatesRouteSiteAndOperator() {
        fun capture(
            scope: KTableForCondition<KPojo>, site: String, op: SqlBinaryOperator, value: Int?,
            candidate: SqlExpr? = null
        ) = scope.compiledScalarComparison(
            site, 1L, op, field, value, typeOf<Int?>(), null, paired = true, candidate = candidate
        )
        val equal = SqlBinaryOperator.Equal
        val initial = capture(KTableForCondition(), "journal", equal, 1)
        val routed = KTableForCondition<KPojo>(route)
        val changed = capture(routed, "journal", equal, 2, initial)
        assertEquals(SqlExpr.Column("ledger", "entry_id"), initial.left)
        assertEquals(SqlExpr.Column("history", "oldKey"), changed.left)
        val slot = SqlParameter.SlotRef("journal", 0)
        val first = routed.compiledSqlSlots.binding(slot, 0)
        assertEquals(2, first.value)
        assertEquals("archive", first.field?.tableName)
        assertNotSame(field, first.field)
        val again = capture(routed, "journal", equal, 3, changed)
        assertEquals(changed.copy(right = SqlExpr.Parameter(slot.copy(slotId = 1))), again)
        assertEquals(3, routed.compiledSqlSlots.binding(slot.copy(slotId = 1), 0).value)
        val next = KTableForCondition<KPojo>(route)
        assertSame(changed, capture(next, "journal", equal, 4, changed))
        val other = capture(next, "other", equal, 5, changed)
        assertEquals(SqlExpr.Parameter(SqlParameter.SlotRef("other", 0)), other.right)
        val different = capture(next, "range", SqlBinaryOperator.GreaterThan, 6, changed)
        assertEquals(SqlBinaryOperator.GreaterThan, different.operator)
        val absent = capture(next, "skipped", SqlBinaryOperator.NotEqual, null, changed)
        assertEquals(SqlExpr.Binary(changed.left, SqlBinaryOperator.Is(true), SqlExpr.NullLiteral), absent)
        assertEquals(listOf<Any?>(4, 5, 6), next.compiledSqlSlots.snapshot().values.map { it.single().value })
    }

    /** A function's target type is independent from the physical type of its argument. */
    @Test
    fun functionQualificationDoesNotEscapeTheJoinScope() {
        fun argument(): SqlExpr {
            val scope = KTableForCondition<KPojo>(route)
            val comparison = scope.compiledScalarComparison(
                "entry_length", 2L, SqlBinaryOperator.GreaterThan, field, 5, typeOf<Int>(), null,
                functionName = "length", paired = true
            )
            val value = scope.compiledSqlSlots.binding(SqlParameter.SlotRef("entry_length", 0), 0)
            assertEquals("length", value.field?.name)
            assertEquals(typeOf<Int>(), value.sourceType)
            return (comparison.left as SqlExpr.Function).args.single()
        }
        assertEquals(SqlExpr.Column(columnName = "oldKey"), argument())
        assertEquals(SqlExpr.Column("history", "oldKey"), KronosFunctionExpressions.withQualifiedFieldArgs { argument() })
        assertEquals(SqlExpr.Column(columnName = "oldKey"), argument())
    }

    /** Empty membership has an identity. A nonempty array keeps its expansion marker and object identity. */
    @Test
    fun everyArrayKindRespectsEmptyAndNonemptyMembership() {
        val empty = listOf<Any>(
            emptyArray<String>(), booleanArrayOf(), charArrayOf(), byteArrayOf(), shortArrayOf(),
            intArrayOf(), longArrayOf(), floatArrayOf(), doubleArrayOf()
        )
        val filled = listOf<Any>(
            arrayOf("x", null), booleanArrayOf(false), charArrayOf('x'), byteArrayOf(1), shortArrayOf(2),
            intArrayOf(3), longArrayOf(4), floatArrayOf(5f), doubleArrayOf(6.0)
        )
        for (negated in listOf(true, false)) {
            for (index in empty.indices) {
                val scope = KTableForCondition<KPojo>()
                assertNull(scope.inConditionExpr(field, null, negated, null))
                assertEquals(SqlExpr.BooleanLiteral(negated), scope.inConditionExpr(field, null, negated, empty[index]))
                assertTrue(scope.capturedValues.isEmpty())
                val parameter = SqlExpr.Parameter(SqlParameter.Named("entryList"), expandAsList = true)
                val expected = SqlExpr.In(
                    SqlExpr.Column("ledger", "entry_id"), SqlInRightOperand.Values(listOf(parameter)), negated
                )
                assertEquals(expected, scope.inConditionExpr(field, null, negated, filled[index]))
                assertSame(filled[index], scope.parameterValues["entryList"])
                assertSame(field, scope.parameterFields["entryList"])
            }
        }
    }

    @Test
    fun independentCallbacksPromoteBothMapsOnFirstFieldAccess() {
        val user = SubqueryUser()
        val captures = mutableListOf<KTableForCondition<SubqueryUser>>()
        val callback: KTableForCondition<SubqueryUser>.(SubqueryUser) -> Unit = { owner ->
            assertSame(user, owner)
            captures.add(this)
        }
        user.afterFilter(callback)
        user.afterFilter(route, callback)
        val (plain, routed) = captures
        assertNull(plain.sourceBinding)
        assertSame(route, routed.sourceBinding)
        routed.bindParameter(field, null, "key")
        routed.bindParameter(field, 12, "key@1")
        val exposed = routed.parameterFields
        assertNull(routed.firstParameter)
        assertNull(routed.secondParameter)
        assertEquals(SqlExpr.Parameter(SqlParameter.Named("key@2")), routed.bindParameter(field, 13, "key"))
        assertSame(exposed, routed.parameterFields)
        assertEquals(listOf("key", "key@1", "key@2"), exposed.keys.toList())
        assertEquals(listOf<Any?>(null, 12, 13), routed.parameterValues.values.toList())
        assertTrue(plain.capturedFields.isEmpty())
        assertTrue(plain.capturedValues.isEmpty())
    }
}
