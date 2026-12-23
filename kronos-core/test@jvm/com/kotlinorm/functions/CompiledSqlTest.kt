/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForInsertSelect
import com.kotlinorm.beans.dsl.KTableForReference
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.subquery.SubqueryOrderArchive
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.codec.PreparedValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class CompiledSqlTest : MysqlTestBase() {
    private val row = SubqueryOrderArchive(id = 1, userId = 2)
    private val userId = compiledColumn(row, "userId")

    @Test
    fun safeLetComparisonKeepsNullOnlyForMissingReceiver() {
        val other = compiledColumn(row, "id")
        for ((kind, equal) in listOf("EQ" to true, "NOT_EQ" to false)) {
            val direct = assertIs<SqlExpr.Binary>(compiledLetComparison(kind, userId, 2).expr)
            assertEquals(if (equal) SqlBinaryOperator.Equal else SqlBinaryOperator.NotEqual, direct.operator)
            val absent = assertIs<SqlExpr.Case>(compiledLetComparison(kind, userId, null).expr)
            assertEquals(SqlExpr.NullLiteral, absent.branches.single().then)
            assertEquals(compiledBinary("EQ", userId, null).expr, absent.branches.single().`when`)
            assertEquals(SqlExpr.BooleanLiteral(!equal), absent.default)
            val columns = assertIs<SqlExpr.Case>(compiledLetComparison(kind, userId, other).expr)
            assertEquals(absent.branches, columns.branches)
            assertEquals(SqlBinaryOperator.IsDistinctFrom(withNot = equal), assertIs<SqlExpr.Binary>(columns.default).operator)
        }
    }

    @Test
    fun substringConvertsZeroBasedIndicesAndExclusiveEnd() {
        val from = SqlExpr.NumberLiteral("2")
        val start = SqlExpr.Binary(from, SqlBinaryOperator.Plus, SqlExpr.NumberLiteral("1"))
        val text = SqlExpr.StringLiteral("abcdef")
        val range = assertIs<SqlExpr.Function>(compiledFunction("kotlin.substringRange", "abcdef", 2, 5).expr)
        val suffix = assertIs<SqlExpr.Function>(compiledFunction("kotlin.substringFrom", "abcdef", 2).expr)
        assertEquals(listOf(text, start, SqlExpr.Binary(SqlExpr.NumberLiteral("5"), SqlBinaryOperator.Minus, from)), range.args)
        assertEquals(listOf(text, start, SqlExpr.Binary(SqlExpr.NumberLiteral(Int.MAX_VALUE.toString()), SqlBinaryOperator.Minus, start)), suffix.args)
    }

    @Test
    fun nestedCasePreservesBranchPriorityAndDefault() {
        val first = compiledBinary("NULL_SAFE_EQ", userId, null)
        val second = compiledBinary("GT_EQ", userId, 10)
        val fallback = compiledCase(second, "large", "small")
        val result = assertIs<SqlExpr.Case>(compiledCase(first, "missing", fallback).expr)
        assertEquals(listOf(first.expr, second.expr), result.branches.map { it.`when` })
        assertEquals(listOf("missing", "large"), result.branches.map { (it.then as SqlExpr.StringLiteral).string })
        assertEquals(SqlExpr.StringLiteral("small"), result.default)
    }

    @Test
    fun projectionAliasesDoNotRenameSourceFieldsOrFunctions() {
        val scope = KTableForSelect<SubqueryOrderArchive>()
        val function = compiledFunction("abs", userId)
        compiledProject(scope, userId, "account")
        compiledProject(scope, userId, "")
        compiledProject(scope, function, "distance")
        compiledProject(scope, function, "")
        compiledProject(scope, "42", "answer")
        compiledProject(scope, "1", "")
        assertEquals(listOf("account", "userId"), scope.fields.map { it.name })
        assertEquals(listOf("distance", "abs", "answer", null), scope.selectItems.map { (it as SqlSelectItem.Expr).alias })
        assertEquals("userId", userId.name)
        assertNull(function.alias)
        assertFailsWith<IllegalStateException> { compiledProject(scope, 42, "") }
    }

    /** The compiled default belongs to the current invocation, and explicit directions still take priority. */
    @Test
    fun compiledAndPublicSortKeysShareDirectionRules() {
        val compiled = KTableForSort<SubqueryOrderArchive>(defaultOrdering = SqlOrdering.Desc)
        val manual = KTableForSort<SubqueryOrderArchive>(defaultOrdering = SqlOrdering.Desc)
        compiledSort(compiled, userId, "")
        compiledSort(compiled, userId, "asc")
        manual.addSortField(userId)
        manual.addSortField(userId to SqlOrdering.Asc)
        assertEquals(manual.sortedItems, compiled.sortedItems)
        assertEquals(listOf(SqlOrdering.Desc, SqlOrdering.Asc), compiled.sortedItems.map { it.ordering })
    }

    @Test
    fun wholeRowProjectionAndSortKeepPhysicalColumnOrder() {
        val scope = KTableForSelect<SubqueryOrderArchive>()
        val sort = KTableForSort<SubqueryOrderArchive>()
        compiledAll(scope, row)
        compiledAll(sort, row)
        compiledSort(sort, row, "desc")
        val columns = listOf("id", "user_id", "status")
        assertEquals(columns, scope.fields.map { it.columnName })
        assertEquals(columns + columns, sort.sortedItems.map { (it as KTableForSort.SortItem.FieldItem).field.columnName })
        assertEquals(List(3) { SqlOrdering.Asc } + List(3) { SqlOrdering.Desc }, sort.sortedItems.map { it.ordering })
        compiledSort(sort, "2", "desc")
        assertEquals(KTableForSort.SortItem.ExpressionItem(SqlExpr.NumberLiteral("2"), SqlOrdering.Desc), sort.sortedItems.last())
        val absolute = compiledFunction("abs", userId)
        compiledSort(sort, absolute, "asc")
        assertEquals(KTableForSort.SortItem.ExpressionItem(absolute.expr, SqlOrdering.Asc), sort.sortedItems.last())
    }

    @Test
    fun filterNullAndOptionalPredicateUseDifferentContracts() {
        val scope = KTableForCondition<SubqueryOrderArchive>()
        scope.sourceValues["userId"] = 2
        assertEquals(2, compiledSourceValue(scope, "userId"))
        for (kind in listOf("NULL_SAFE_EQ", "NULL_SAFE_NE", "EQ", "NOT_EQ")) {
            val negated = kind == "NULL_SAFE_NE" || kind == "NOT_EQ"
            val expr = assertIs<SqlExpr.Binary>(compiledFilterEquality(scope, kind, userId, null))
            assertEquals(SqlBinaryOperator.Is(negated), expr.operator)
            assertEquals(SqlExpr.NullLiteral, expr.right)
            assertNull(compiledPredicate(scope, kind, userId, null))
        }
        assertEquals(0, scope.parameterValues.size)
    }

    @Test
    fun predicatesBindArgumentsAndPreserveNegation() {
        val operators = mapOf(
            "LT" to SqlBinaryOperator.LessThan, "LT_EQ" to SqlBinaryOperator.LessThanEqual,
            "GT" to SqlBinaryOperator.GreaterThan, "GT_EQ" to SqlBinaryOperator.GreaterThanEqual,
            "EQ" to SqlBinaryOperator.Equal, "NOT_EQ" to SqlBinaryOperator.NotEqual,
            "NULL_SAFE_EQ" to SqlBinaryOperator.IsDistinctFrom(true),
            "NULL_SAFE_NE" to SqlBinaryOperator.IsDistinctFrom(false),
            "REGEXP" to SqlBinaryOperator.Regexp, "NOT_REGEXP" to SqlBinaryOperator.NotRegexp
        )
        val scope = KTableForCondition<SubqueryOrderArchive>()
        for ((kind, operator) in operators) {
            val result = assertIs<SqlExpr.Binary>(compiledPredicate(scope, kind, userId, 7))
            assertEquals(operator, result.operator, kind)
            assertIs<SqlExpr.Parameter>(result.right)
        }
        assertEquals(operators.size, scope.parameterValues.size)
        assertFailsWith<IllegalStateException> { compiledPredicate(scope, "INVALID", userId, 0) }
    }

    @Test
    fun stringPredicatesPlaceWildcardsOnlyWhereRequested() {
        for ((kind, pattern) in mapOf("CONTAINS" to "%ab%", "STARTS" to "ab%", "ENDS" to "%ab")) {
            val scope = KTableForCondition<SubqueryOrderArchive>()
            val expr = assertIs<SqlExpr.Like>(compiledPredicate(scope, kind, userId, "ab"))
            assertEquals(pattern, assertIs<PreparedValue>(scope.parameterValues.values.single()).value)
            assertEquals(false, expr.withNot)
        }
        val scope = KTableForCondition<SubqueryOrderArchive>()
        val function = compiledFunction("lower", userId)
        for (kind in listOf("LIKE", "NOT_LIKE")) {
            val expr = assertIs<SqlExpr.Like>(compiledPredicate(scope, kind, function, "ab%"))
            assertEquals(function.expr, expr.expr)
            assertEquals(kind == "NOT_LIKE", expr.withNot)
        }
    }

    @Test
    fun combinedPredicatesKeepRangeAndMembership() {
        val scope = KTableForCondition<SubqueryOrderArchive>()
        val inside = assertIs<SqlExpr.Between>(compiledPredicate(scope, "BETWEEN", userId, 1..3))
        assertEquals(SqlExpr.NumberLiteral("1"), inside.start)
        assertEquals(SqlExpr.NumberLiteral("3"), inside.end)
        val outside = compiledPredicate(scope, "NOT_BETWEEN", userId, 1..3)
        assertEquals(inside.copy(withNot = true), outside)
        val member = assertIs<SqlExpr.In>(compiledPredicate(scope, "IN", userId, listOf(4, 5)))
        val either = compiledPredicate(scope, "OR", inside, member)
        val both = compiledPredicate(scope, "AND", outside, member)
        compiledFilter(scope, either)
        compiledFilter(scope, both)
        assertEquals(
            SqlExpr.Binary(
                SqlExpr.Binary(inside, SqlBinaryOperator.Or, member),
                SqlBinaryOperator.And,
                SqlExpr.Binary(inside.copy(withNot = true), SqlBinaryOperator.And, member)
            ),
            scope.sqlExpr
        )
    }

    @Test
    fun writesCaptureReferencesWithoutMutatingTheSource() {
        val current = compiledCurrent(row, "userId")
        val incoming = compiledIncoming(row, "userId")
        assertEquals(SqlExpr.Column("tb_subquery_order_archive", "user_id"), current)
        assertEquals(SqlExpr.ExcludedColumn(SqlIdentifier.of("user_id")), incoming)
        val update = KTableForSet<SubqueryOrderArchive>()
        compiledSet(update, userId, incoming)
        assertEquals(incoming, update.fieldParamMap[userId])
        assertEquals(9, compiledAssignment(update, userId, 9))
        assertEquals(9, update.fieldParamMap[userId])
        assertEquals(2, row.userId)

        val insert = KTableForInsertSelect<SubqueryOrderArchive>()
        compiledInsert(insert, current)
        compiledInsert(insert, null)
        assertEquals(listOf<Any?>(current, null), insert.values)
        val reference = KTableForReference<SubqueryOrderArchive>()
        compiledReference(reference, row, "userId")
        assertEquals("user_id", reference.fields.single().columnName)
    }
}
