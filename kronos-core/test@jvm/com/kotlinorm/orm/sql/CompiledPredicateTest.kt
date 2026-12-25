/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.sql

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.functions.compiledCachedPredicate
import com.kotlinorm.functions.compiledElementGroup
import com.kotlinorm.functions.compiledMappedCondition
import com.kotlinorm.functions.compiledFieldComparison
import com.kotlinorm.functions.compiledFieldMembership
import com.kotlinorm.functions.compiledLogicalPredicate
import com.kotlinorm.functions.compiledBindSlot
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class CompiledPredicateTest {
    private val id = Field("user_id", "userId", tableName = "users")

    /** Changing list cardinality preserves one expanding node and fresh per-query data. */
    @Test
    fun listBindingsAreLocalAndDuplicateNamesStayDistinct() {
        val first = KTableForCondition<KPojo>()
        val second = KTableForCondition<KPojo>()
        val array = intArrayOf(1, 2)
        val left = compiledFieldMembership(first, "membership", id, array, false)
        val right = compiledFieldMembership(second, "membership", id, listOf(4), false)
        assertSame(left, right)
        assertSame(array, first.parameterValues["userIdList"])
        assertEquals(listOf(4), second.parameterValues["userIdList"])
        assertSame(id, second.parameterFields["userIdList"])

        // A second use in the same scope receives the next parameter name.
        val repeated = compiledFieldMembership(second, "membership", id, listOf(8, 9), true)
        val predicate = assertIs<SqlExpr.In>(repeated)
        assertEquals(true, predicate.withNot)
        val items = assertIs<SqlInRightOperand.Values>(predicate.`in`).items
        assertEquals(listOf(SqlExpr.Parameter(SqlParameter.Named("userIdList@1"), true)), items)
        assertEquals(listOf(8, 9), second.parameterValues["userIdList@1"])
    }

    /**
     * The list can be empty, populated, then empty again at the same call site. A caller
     * that supplies only one iterator must see no separate probe before the JDBC snapshot.
     */
    @Test
    fun singlePassMembershipUsesCurrentValuesAndWidth() {
        for (size in listOf(0, 100, 2, 100, 0)) {
            var traversals = 0
            val values = Iterable {
                check(++traversals == 1)
                (1..size).iterator()
            }
            val scope = KTableForCondition<KPojo>()
            val node = compiledFieldMembership(scope, "once", id, values, false)
            assertEquals(1, traversals)
            if (size == 0) {
                assertEquals(SqlExpr.BooleanLiteral(false), node)
                assertEquals(0, scope.parameterValues.size)
            } else {
                assertIs<SqlExpr.In>(node)
                assertEquals((1..size).toList(), scope.parameterValues["userIdList"])
            }
        }
    }

    /**
     * Both element matchers run in source order even when the left result is absent.
     * Empty groups disappear without removing their neighbours from the outer fold.
     */
    @Test
    fun groupedMatcherEvaluatesEveryLeafOnce() {
        val scope = KTableForCondition<KPojo>()
        val calls = mutableListOf<String>()
        val left = SqlExpr.Column(columnName = "a")
        val right = SqlExpr.Column(columnName = "b")
        val predicate = compiledElementGroup(scope, "OR", { value ->
            calls.add("L$value")
            left.takeIf { value == 1 }
        }, { value ->
            calls.add("R$value")
            right.takeIf { value != 2 }
        })
        val result = compiledMappedCondition(scope, listOf(1, 2, 3), "AND", predicate)
        assertEquals(listOf("L1", "R1", "L2", "R2", "L3", "R3"), calls)
        val first = SqlExpr.Binary(left, SqlBinaryOperator.Or, right)
        assertEquals(SqlExpr.Binary(first, SqlBinaryOperator.And, right), result)
    }

    @Test
    fun emptyAndMissingListsRetainWritePolicy() {
        val scope = KTableForCondition<KPojo>()
        assertNull(compiledFieldMembership(scope, "missing", id, null, false))
        scope.operationType = KOperationType.DELETE
        assertEquals(SqlExpr.BooleanLiteral(false), compiledFieldMembership(scope, "missing", id, null, false))
        assertEquals(SqlExpr.BooleanLiteral(true), compiledFieldMembership(scope, "missing", id, intArrayOf(), true))
        assertEquals(0, scope.parameterValues.size)
    }

    /** Reusing a clause with another table alias must change every affected child and parent. */
    @Test
    fun joinAliasesAndGatesParticipateInShape() {
        fun clause(alias: String): SqlExpr.Binary {
            val scope = KTableForCondition<KPojo>(SourceBinding(alias = alias))
            val field = Field("other", "other")
            val comparison = compiledCachedPredicate(scope, "compare", "LT", id, field, true)
            val nullTest = compiledCachedPredicate(scope, "null_test", "NULL", id, null, false)
            assertSame(comparison, compiledLogicalPredicate("either", SqlBinaryOperator.Or, comparison, null))
            return assertIs<SqlExpr.Binary>(compiledLogicalPredicate("either", SqlBinaryOperator.Or, comparison, nullTest))
        }

        val first = clause("a")
        assertSame(first, clause("a"))
        val changed = clause("b")
        assertNotSame(first, changed)
        assertEquals(SqlBinaryOperator.Or, changed.operator)
        val left = assertIs<SqlExpr.Binary>(changed.left)
        assertEquals(SqlBinaryOperator.GreaterThanEqual, left.operator)
        assertEquals("b", assertIs<SqlExpr.Column>(left.left).tableName)
    }

    /** A reused logical site distinguishes operator, child order and fresh named bindings. */
    @Test
    fun namedBoundsShareOnlySyntax() {
        fun range(lower: Int, upper: Int): SqlExpr.Binary {
            val scope = KTableForCondition<KPojo>()
            val start = compiledFieldComparison(scope, "lower", SqlBinaryOperator.GreaterThanEqual, id, lower)
            val end = compiledFieldComparison(scope, "upper", SqlBinaryOperator.LessThan, id, upper)
            assertEquals(mapOf<String, Any?>("userIdMin" to lower, "userIdMax" to upper), scope.parameterValues)
            assertSame(start, compiledLogicalPredicate("bounds", SqlBinaryOperator.And, null, start))
            return assertIs<SqlExpr.Binary>(compiledLogicalPredicate("bounds", SqlBinaryOperator.And, start, end))
        }
        val first = range(1, 10)
        assertSame(first, range(20, 30))
        val changed = compiledLogicalPredicate("bounds", SqlBinaryOperator.Or, first.left, first.right)
        assertEquals(SqlBinaryOperator.Or, assertIs<SqlExpr.Binary>(changed).operator)
        val reversed = compiledLogicalPredicate("bounds", SqlBinaryOperator.And, first.right, first.left)
        assertSame(first.right, assertIs<SqlExpr.Binary>(reversed).left)
    }

    /** A nested clause may have already claimed the local slot before a later comparison. */
    @Test
    fun repeatedSlotUsesItsAssignedPlaceholder() {
        val scope = KTableForCondition<KPojo>()
        val first = compiledBindSlot(scope, "repeated", 0, 1, id, null, null)
        val second = compiledBindSlot(scope, "repeated", 0, 2, id, null, null)
        val left = assertIs<SqlParameter.SlotRef>(first.parameter)
        val right = assertIs<SqlParameter.SlotRef>(second.parameter)
        assertEquals(0, left.slotId)
        assertEquals(1, right.slotId)
        assertEquals(1, scope.compiledSqlSlots.binding(left, 0).value)
        assertEquals(2, scope.compiledSqlSlots.binding(right, 0).value)
    }

    @Test
    fun unsafeAndLiteralChildrenStayOutOfSharedTrees() {
        val column = SqlExpr.Column(columnName = "flag")
        fun pair(child: SqlExpr) = compiledLogicalPredicate("unsafe_child", SqlBinaryOperator.And, child, column)
        assertNotSame(pair(SqlExpr.StringLiteral("data")), pair(SqlExpr.StringLiteral("data")))
        assertNotSame(pair(SqlExpr.UnsafeRaw("1 = 1")), pair(SqlExpr.UnsafeRaw("1 = 1")))
    }
}
