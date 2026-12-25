/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The public syntax API accepts expression trees independently of the compiler's DSL checks. */
class DialectFunctionContractTest {
    private val logDialects = listOf(SqlDialect.H2, SqlDialect.MySql, SqlDialect.PostgreSql, SqlDialect.SQLite, SqlDialect.Oracle)

    @Test
    fun logarithmOnlySwapsValueAndBaseForTwoArguments() {
        for (dialect in logDialects) {
            val log = builtin(SqlBuiltinFunction.Log, named("value"), named("base"))
            assertEquals("LOG(:base, :value)", log.toSql(dialect))
            assertOtherAritiesStayIntact(SqlBuiltinFunction.Log, dialect)
        }
    }

    @Test
    fun substringAndPaddingDoNotDiscardExtraArguments() {
        for (dialect in listOf(SqlDialect.SQLite, SqlDialect.Oracle)) {
            assertOtherAritiesStayIntact(SqlBuiltinFunction.Left, dialect)
            assertOtherAritiesStayIntact(SqlBuiltinFunction.Right, dialect)
            assertOtherAritiesStayIntact(SqlBuiltinFunction.Repeat, dialect)
        }
        assertEquals("SUBSTR()", builtin(SqlBuiltinFunction.Substring).toSql(SqlDialect.PostgreSql))
        assertEquals("SUBSTR(:s)", builtin(SqlBuiltinFunction.Substring, named("s")).toSql(SqlDialect.PostgreSql))
    }

    @Test
    fun arithmeticAdaptersPreserveCallsThatDoNotMatchTheirSignatures() {
        assertOtherAritiesStayIntact(SqlBuiltinFunction.Truncate, SqlDialect.SQLite)
        assertOtherAritiesStayIntact(SqlBuiltinFunction.Truncate, SqlDialect.SqlServer)
        val ln = builtin(SqlBuiltinFunction.NaturalLog)
        assertEquals("LN()", ln.toSql(SqlDialect.SqlServer))
        assertEquals("LN(1, 2)", ln.copy(args = listOf(num("1"), num("2"))).toSql(SqlDialect.SqlServer))
        assertEquals("PI(2)", builtin(SqlBuiltinFunction.Pi, num("2")).toSql(SqlDialect.Oracle))
    }

    /** A two-operand rewrite must leave partial calls and extensions with extra operands unchanged. */
    private fun assertOtherAritiesStayIntact(function: SqlBuiltinFunction, dialect: SqlDialect) {
        val name = function.standardSqlName
        val call = builtin(function)
        assertEquals("$name()", call.toSql(dialect), dialect.family.name)
        assertEquals("$name(:value)", call.copy(args = listOf(named("value"))).toSql(dialect))
        val extended = call.copy(args = listOf(named("value"), named("width"), named("option")))
        assertEquals("$name(:value, :width, :option)", extended.toSql(dialect))
    }

    /** Keep all modifiers on a call when the dialect's one-argument rewrite cannot express them. */
    @Test
    fun groupConcatDoesNotDropDistinctOrderingOrCustomSeparators() {
        val call = builtin(SqlBuiltinFunction.GroupConcat, named("value"))
        val distinct = call.copy(quantifier = SqlQuantifier.Distinct)
        val ordered = call.copy(withinGroup = listOf(SqlOrderingItem(named("position"))))
        val custom = call.copy(args = call.args + named("separator"))
        for (dialect in listOf(SqlDialect.PostgreSql, SqlDialect.Oracle, SqlDialect.SqlServer)) {
            assertEquals("GROUP_CONCAT(DISTINCT :value)", distinct.toSql(dialect))
            assertEquals("GROUP_CONCAT(:value) WITHIN GROUP (ORDER BY :position ASC)", ordered.toSql(dialect))
            assertEquals("GROUP_CONCAT(:value, :separator)", custom.toSql(dialect))
        }
    }

    @Test
    fun mysqlOnlyFlattensNestedBuiltinConcatenation() {
        val raw = SqlExpr.Function(id("CONCAT"), args = listOf(named("a"), named("b")))
        val nested = builtin(SqlBuiltinFunction.Concatenate, raw, named("c"))
        val outer = builtin(SqlBuiltinFunction.Concatenate, nested, named("d"))
        assertEquals("CONCAT(CONCAT(:a, :b), :c, :d)", outer.toSql(SqlDialect.MySql))
    }

    @Test
    fun sqlServerOnlyRequiresOrderingForRowNumber() {
        val dialect = SqlDialect.SqlServer
        val ordered = SqlWindow(orderBy = listOf(SqlOrderingItem(col("id"))))
        val rowNumber = SqlExpr.Window(builtin(SqlBuiltinFunction.RowNumber), ordered)
        assertEquals("ROW_NUMBER() OVER (ORDER BY [id] ASC)", rowNumber.toSql(dialect))
        val sum = SqlExpr.Window(builtin(SqlBuiltinFunction.Sum, col("cost")), SqlWindow())
        assertEquals("SUM([cost]) OVER ()", sum.toSql(dialect))
        assertEquals("COUNT(*) OVER ()", SqlExpr.Window(SqlExpr.CountAsteriskFunc(), SqlWindow()).toSql(dialect))
    }

    @Test
    fun unsupportedRegexAndOrderedSetsFailBeforeProducingSql() {
        for (dialect in listOf(SqlDialect.SqlServer, SqlDialect.SQLite)) {
            val regex = SqlExpr.Binary(col("code"), SqlBinaryOperator.NotRegexp, named("pattern"))
            assertFailsWith<UnsupportedOperationException> { regex.toSql(dialect) }
            assertFailsWith<UnsupportedOperationException> { regex.copy(operator = SqlBinaryOperator.Regexp).toSql(dialect) }
        }
        val percentile = SqlExpr.Function(id("percentile_cont"), args = listOf(named("fraction")))
        assertFailsWith<UnsupportedOperationException> { percentile.toSql(SqlDialect.SqlServer) }
        assertFailsWith<UnsupportedOperationException> { percentile.toSql(SqlDialect.MySql) }
    }
}
