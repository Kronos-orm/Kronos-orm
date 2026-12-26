/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.functions.bindColumnComparison
import com.kotlinorm.functions.bindFieldComparison
import com.kotlinorm.functions.bindFieldMembership
import com.kotlinorm.functions.bindLogicalPredicate
import com.kotlinorm.functions.bindWhere
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.compiledFieldMembership
import com.kotlinorm.functions.compiledFilter
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.ToFilter
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Test the emitted sequence directly so planner caching cannot disguise a second AST construction. */
class BoundPredicateTreeTest : MysqlTestBase() {
    private val row = ReuseParent()
    private val id = snapshotColumn("reuse_parent", "id")
    private val name = snapshotColumn("reuse_parent", "name")
    private val first = SqlParameter.SlotRef("first_id", 0)
    private val second = SqlParameter.SlotRef("other_name", 0)
    private val third = SqlParameter.SlotRef("excluded_id", 0)
    private val equal = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(first))
    private val other = SqlExpr.Binary(name, SqlBinaryOperator.Equal, SqlExpr.Parameter(second))
    private val except = SqlExpr.Binary(id, SqlBinaryOperator.NotEqual, SqlExpr.Parameter(third))
    private val alternatives = SqlExpr.Binary(equal, SqlBinaryOperator.Or, other)
    private val root = SqlExpr.Binary(alternatives, SqlBinaryOperator.And, except)
    private val membership = SqlExpr.In(
        id,
        SqlInRightOperand.Values(listOf(SqlExpr.Parameter(SqlParameter.Named("idList"), expandAsList = true)))
    )

    /** Model the left-to-right calls emitted for (id == key || name == text) && id != excluded. */
    private fun record(scope: KTableForCondition<ReuseParent>, key: Int?, text: String, excluded: Int?) {
        val left = bindLogicalPredicate(
            alternatives,
            bindColumnComparison(scope, equal, row, "id", key, typeOf<Int>()),
            bindColumnComparison(scope, other, row, "name", text, typeOf<String>())
        )
        val right = bindColumnComparison(scope, except, row, "id", excluded, typeOf<Int>())
        compiledFilter(scope, bindLogicalPredicate(root, left, right))
    }

    /**
     * All three leaves and both logical nodes can survive a change of values. Each
     * invocation retains its own source types and execution values after later calls.
     */
    @Test
    fun stableMixedTypesReuseTheEntireTree() {
        val query = row.select().cascade(false)
        val scope = KTableForCondition<ReuseParent>(query.context.sourceBinding)
        record(scope, 4, "Ada", 7)
        assertSame(root, scope.sqlExpr)
        query.context.capturePredicate(scope, false)
        val slots = query.context.compiledSqlSlots
        assertEquals(typeOf<Int>(), slots.binding(first, 0).sourceType)
        assertEquals(typeOf<String>(), slots.binding(second, 0).sourceType)
        val next = KTableForCondition<ReuseParent>(query.context.sourceBinding)
        record(next, 21, "Lin", 32)
        assertSame(root, next.sqlExpr)
        assertEquals("Lin", next.compiledSqlSlots.binding(second, 0).value)
        val task = query.build(SampleMysqlJdbcWrapper()).atomicTask
        assertEquals(listOf<Any?>(4, "Ada", 7), task.parsed().jdbcValuesForExecution().toList())
    }

    /**
     * A previous clause can own the first slot. The callback receiver can also escape,
     * so importing its tree must both rebase the collision and isolate later mutations.
     */
    @Test
    fun nestedImportKeepsPriorAndLaterBindingsIndependent() {
        val query = row.select().cascade(false).bindWhere(equal, "id", 1, typeOf<Int>())
        val scope = KTableForCondition<ReuseParent>(query.context.sourceBinding)
        record(scope, 2, "Lin", 9)
        query.context.capturePredicate(scope, false)
        scope.compiledSqlSlots.clear()
        val task = query.build(SampleMysqlJdbcWrapper()).atomicTask
        assertEquals(listOf<Any?>(1, 2, "Lin", 9), task.parsed().jdbcValuesForExecution().toList())
        assertEquals(1, query.context.compiledSqlSlots.binding(first, 0).value)
        assertEquals(2, query.context.compiledSqlSlots.binding(first.copy(slotId = 1), 0).value)
        assertSame(first, (equal.right as SqlExpr.Parameter).parameter)
    }

    /**
     * An equality to null has no placeholder. The unaffected sibling remains identical
     * and a later non-null call still sees the original comparison rather than IS NULL.
     */
    @Test
    fun nullEqualityReplacesOnlyItsAncestorPath() {
        val binding = row.select().context.sourceBinding
        val scope = KTableForCondition<ReuseParent>(binding)
        record(scope, null, "Ada", null)
        val changed = scope.sqlExpr as SqlExpr.Binary
        val left = changed.left as SqlExpr.Binary
        assertNotSame(root, changed)
        assertNotSame(alternatives, left)
        assertSame(other, left.right)
        assertEquals(SqlExpr.Binary(id, SqlBinaryOperator.Is(false), SqlExpr.NullLiteral), left.left)
        assertEquals(SqlExpr.Binary(id, SqlBinaryOperator.Is(true), SqlExpr.NullLiteral), changed.right)
        assertEquals(setOf(second), scope.compiledSqlSlots.snapshot().keys)
        val next = KTableForCondition<ReuseParent>(binding)
        record(next, 2, "Ada", 4)
        assertSame(root, next.sqlExpr)
    }

    /** Reusing one named leaf must not replace an earlier occurrence or a later typed slot. */
    @Test
    fun duplicatedNamedLeafKeepsItsOwnSuffix() {
        val query = row.select().cascade(false)
        val scope = KTableForCondition<ReuseParent>(query.context.sourceBinding)
        val field = compiledColumn(row, "id")
        val named = equal.copy(right = SqlExpr.Parameter(SqlParameter.Named("id")))
        val either = SqlExpr.Binary(named, SqlBinaryOperator.Or, named)
        val left = bindLogicalPredicate(
            either, bindFieldComparison(scope, named, field, 4), bindFieldComparison(scope, named, field, 8)
        ) as SqlExpr.Binary
        assertSame(named, left.left)
        assertEquals(SqlExpr.Parameter(SqlParameter.Named("id@1")), (left.right as SqlExpr.Binary).right)
        val right = bindColumnComparison(scope, except, row, "id", 5, typeOf<Int>())
        compiledFilter(scope, bindLogicalPredicate(root.copy(left = either), left, right))
        query.context.capturePredicate(scope, false)
        val task = query.build(SampleMysqlJdbcWrapper()).atomicTask
        assertEquals(listOf<Any?>(4, 8, 5), task.parsed().jdbcValuesForExecution().toList())
    }

    /** Omitted IN is neutral. An empty IN is an explicit FALSE and must not be discarded. */
    @Test
    fun missingAndEmptyMembershipRespectTheCallbackPolicy() {
        val binding = row.select().context.sourceBinding
        val field = compiledColumn(row, "id")
        val parent = SqlExpr.Binary(membership, SqlBinaryOperator.Or, other)
        val scope = KTableForCondition<ReuseParent>(binding)
        val missing = bindFieldMembership(scope, membership, field, null)
        assertNull(missing)
        assertSame(other, bindLogicalPredicate(parent, missing, other))
        assertNull(bindLogicalPredicate(parent, missing, missing))
        val empty = bindFieldMembership(scope, membership, field, intArrayOf())
        assertEquals(SqlExpr.BooleanLiteral(false), empty)
        assertEquals(parent.copy(left = SqlExpr.BooleanLiteral(false)), bindLogicalPredicate(parent, empty, other))
        assertTrue(scope.capturedValues.isEmpty())
        scope.operationType = KOperationType.DELETE
        val negative = membership.copy(withNot = true)
        val expected = compiledFieldMembership(scope, "absent", field, null, true)
        assertEquals(expected, bindFieldMembership(scope, negative, field, null))
    }

    /**
     * A constant membership node can be used for varying cardinalities. Compare both
     * polarities to a callback passed by reference, including the empty-input policy.
     */
    @Test
    fun directMembershipMatchesTheOrdinaryWhereCallback() {
        val wrapper = SampleMysqlJdbcWrapper()
        for (negated in listOf(false, true)) {
            val predicate = membership.copy(withNot = negated)
            for (ids in listOf(emptyList(), listOf(5), listOf(6, 7))) {
                val callback: ToFilter<ReuseParent, Boolean?> = {
                    val field = compiledColumn(it, "id")
                    compiledFilter(this, compiledFieldMembership(this, "ids", field, ids, negated))
                }
                val expected = row.select().where(callback).toSqlQueryPlan(wrapper)
                // A one-shot iterable has no isEmpty() and cannot be inspected twice.
                var reads = 0
                val input = Iterable {
                    reads++
                    ids.iterator()
                }
                val bound = row.select().bindWhere(predicate, "id", input)
                assertEquals(1, reads)
                if (ids.isNotEmpty()) assertSame(predicate, bound.context.where)
                val actual = bound.toSqlQueryPlan(wrapper)
                assertEquals(expected.query, actual.query)
                assertEquals(expected.parameters, actual.parameters)
            }
        }
    }

    /** A one-shot input can only be materialized once. Repeated visits reuse its SQL placeholder. */
    @Test
    fun nestedMembershipCapturesOneShotInputOnce() {
        val scope = KTableForCondition<ReuseParent>(row.select().context.sourceBinding)
        val field = compiledColumn(row, "id")
        var reads = 0
        val values = Iterable {
            reads++
            check(reads == 1) { "Input was consumed twice" }
            listOf(4, 5).iterator()
        }
        assertSame(membership, bindFieldMembership(scope, membership, field, values))
        assertEquals(1, reads)
        assertEquals(listOf(4, 5), scope.capturedValues["idList"])
        val duplicate = bindFieldMembership(scope, membership, field, intArrayOf(11)) as SqlExpr.In
        val item = (duplicate.`in` as SqlInRightOperand.Values).items.single()
        assertEquals(SqlExpr.Parameter(SqlParameter.Named("idList@1"), expandAsList = true), item)
    }
}
