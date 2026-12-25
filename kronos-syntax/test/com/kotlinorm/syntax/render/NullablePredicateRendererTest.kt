/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlCaseBranch
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import kotlin.test.Test
import kotlin.test.assertEquals

class NullablePredicateRendererTest {
    private val scalarDialects = listOf(SqlDialect.Oracle, SqlDialect.SqlServer)

    private fun projectAndFilter(value: SqlExpr) = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(value)),
        from = listOf(table("rows")),
        where = value
    )

    private fun safeComparison(result: SqlExpr): SqlExpr.Case {
        val missing = SqlExpr.Binary(col("a"), SqlBinaryOperator.Is(), SqlExpr.NullLiteral)
        return SqlExpr.Case(listOf(SqlCaseBranch(missing, SqlExpr.NullLiteral)), result)
    }

    /** A skipped let is null. Its non-null receiver may still compare unequal to a missing parameter. */
    @Test
    fun safeComparisonWithMissingArgumentProducesNullableFlag() {
        val query = projectAndFilter(safeComparison(bool(true)))
        val oracle = """CASE WHEN "A" IS NULL THEN NULL ELSE 1 END"""
        val server = "CASE WHEN [a] IS NULL THEN NULL ELSE 1 END"
        assertEquals("""SELECT $oracle FROM "ROWS" WHERE $oracle = 1""", query.toSql(SqlDialect.Oracle))
        assertEquals("SELECT $server FROM [rows] WHERE $server = 1", query.toSql(SqlDialect.SqlServer))
    }

    /** Only the outer safe-call guard may yield null when comparing two columns. */
    @Test
    fun nullSafeComparisonIsScalarInsideCaseButRemainsPredicateInItsOwnGuard() {
        val different = SqlExpr.Binary(col("a"), SqlBinaryOperator.IsDistinctFrom(), col("b"))
        val safe = safeComparison(different)
        for (dialect in scalarDialects) {
            val expected = "CASE WHEN ${col("a").toSql(dialect)} IS NULL THEN NULL " +
                "ELSE CASE WHEN ${different.toSql(dialect)} THEN 1 ELSE 0 END END"
            assertEquals(expected, safe.toSql(dialect))
        }
    }

    /**
     * A projected equality or range must distinguish false from SQL UNKNOWN.
     * The same expression remains an ordinary predicate in WHERE, including NOT BETWEEN.
     */
    @Test
    fun projectionPreservesUnknownWithoutChangingPredicateSyntax() {
        val expressions = listOf(
            col("age").eq(num("18")),
            SqlExpr.Between(col("age"), num("18"), num("65")),
            SqlExpr.Between(col("age"), num("18"), num("65"), withNot = true)
        )
        // Derive the expected flag from the predicate rendered for each dialect's quoting rules.
        for (dialect in scalarDialects) {
            for (expr in expressions) {
                val predicate = expr.toSql(dialect)
                val flag = "CASE WHEN $predicate THEN 1 WHEN NOT ($predicate) THEN 0 ELSE NULL END"
                val expected = "SELECT $flag FROM ${table("rows").toSql(dialect)} WHERE $predicate"
                assertEquals(expected, projectAndFilter(expr).toSql(dialect))
            }
        }
    }

    @Test
    fun updateConvertsTheAssignmentOnlyAndPreservesTheFilter() {
        val equality = SqlExpr.Binary(col("a"), SqlBinaryOperator.IsDistinctFrom(true), col("b"))
        val update = SqlDmlStatement.Update(table("rows"), listOf(set("matched", equality)), equality)
        for (dialect in scalarDialects) {
            val predicate = equality.toSql(dialect)
            val expected = "UPDATE ${table("rows").toSql(dialect)} SET ${col("matched").toSql(dialect)} = " +
                "CASE WHEN $predicate THEN 1 ELSE 0 END WHERE $predicate"
            assertEquals(expected, update.toSql(dialect))
        }
    }

    @Test
    fun nativeBooleanDialectKeepsTheSafeCallResultNullable() {
        val query = projectAndFilter(safeComparison(bool(false)))
        val flag = """CASE WHEN "a" IS NULL THEN NULL ELSE FALSE END"""
        assertEquals("""SELECT $flag FROM "rows" WHERE $flag""", query.toSql(SqlDialect.PostgreSql))
    }
}
