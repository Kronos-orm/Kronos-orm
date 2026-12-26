/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.functions.compiledNullaryProjection
import com.kotlinorm.functions.compiledProjectNullaryFunction
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.SamplePostgresJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StaticFunctionProjectionTest : MysqlTestBase() {
    private val mysql = SampleMysqlJdbcWrapper()

    /** Keep the same SQL and output metadata for default names, explicit aliases and both dialects. */
    @Test
    fun staticItemsMatchTheCallbackForEveryNullaryBuiltin() {
        for (builtin in listOf(SqlBuiltinFunction.Count, SqlBuiltinFunction.Pi, SqlBuiltinFunction.Random)) {
            for (alias in listOf("", "valueLabel")) {
                val item = compiledNullaryProjection(builtin.dslName, alias)
                val function = item.expr as SqlExpr.Function
                val metadata = requireNotNull(item.metadata)
                assertEquals(builtin, function.builtinFunction)
                assertEquals(builtin.standardSqlName, function.name.last)
                assertTrue(function.args.isEmpty())
                assertEquals(alias.ifEmpty { builtin.dslName }, item.alias)
                assertEquals(item.alias, metadata.outputName)
                assertSame(function, metadata.expression)
                assertEquals(SqlSelectItemSourceScope.Aggregate, metadata.scope)
                assertNull(metadata.source)

                // Build the reference via a variable name, keeping it on the callback path.
                val closed = generatedFunctionSelection(builtin.dslName, alias)
                assertEquals(item, closed.items.single())
                val direct = ReuseChild().selectGeneratedExpression<ReuseChild, ReuseChild, ReuseChild>(closed)
                val recorder: com.kotlinorm.beans.dsl.KTableForSelect<ReuseChild>.(ReuseChild) -> Any? = {
                    compiledProjectNullaryFunction(this, builtin.dslName, alias, "nullary_reference")
                }
                val ordinary = ReuseChild().selectGeneratedProjection<ReuseChild, ReuseChild, ReuseChild>(recorder)
                for (wrapper in listOf(mysql, SamplePostgresJdbcWrapper())) {
                    assertEquals(ordinary.toSqlQueryPlan(wrapper).query, direct.toSqlQueryPlan(wrapper).query)
                }
            }
        }
    }

    /** Shared syntax must never let one caller change another caller's bounds or projection list. */
    @Test
    fun onlyTheImmutableItemIsShared() {
        val total = compiledNullaryProjection("count", "total")
        fun query() = ReuseChild().selectGeneratedExpression<ReuseChild, ReuseChild, ReuseChild>(
            PhysicalSelection().apply {
                check(append(total))
                close()
            }
        )
        val first = query().take(1)
        val second = query()
        val left = requireNotNull(first.context.physicalSelection)
        val right = requireNotNull(second.context.physicalSelection)
        assertNotSame(left, right)
        assertSame(total, left.items.single())
        assertSame(total, right.items.single())
        assertFalse(left.append(compiledNullaryProjection("pi", "other")))
        assertTrue(right.fields.isEmpty())
        assertNull((second.toSqlQueryPlan(mysql).query as SqlQuery.Select).limit)
    }

    /** A holder reuses only the closed expression. Each caller owns all query state. */
    @Test
    fun sharedAggregateRetainsIndependentBounds() {
        val selection = generatedFunctionSelection("count", "numberOfMatches")
        fun query() = ReuseChild().selectGeneratedExpression<ReuseChild, ReuseChild, ReuseChild>(selection)
        val limited = query().take(3)
        val unlimited = query()
        assertSame(selection, limited.context.physicalSelection)
        assertSame(selection, unlimited.context.physicalSelection)
        assertFalse(selection.append(compiledNullaryProjection("rand", "extra")))
        assertTrue(selection.fields.isEmpty())
        assertTrue((limited.toSqlQueryPlan(mysql).query as SqlQuery.Select).limit != null)
        assertNull((unlimited.toSqlQueryPlan(mysql).query as SqlQuery.Select).limit)
        assertEquals("numberOfMatches", selection.items.single().alias)
    }

    /** Duplicate names inside a mixed callback are assigned in projection order, independently of the static item. */
    @Test
    fun duplicateLabelsStillUseTheWholeProjection() {
        val recorder: com.kotlinorm.beans.dsl.KTableForSelect<ReuseChild>.(ReuseChild) -> Any? = {
            compiledProjectNullaryFunction(this, "count", "metric", "count_metric")
            compiledProjectNullaryFunction(this, "pi", "metric", "pi_metric")
        }
        val mixed = ReuseChild().selectGeneratedProjection<ReuseChild, ReuseChild, ReuseChild>(recorder)
        val query = mixed.toSqlQueryPlan(mysql).query as SqlQuery.Select
        val labels = query.select.map { (it as SqlSelectItem.Expr).metadata?.outputName }
        assertEquals(listOf("metric", "metric_1"), labels)
    }
}
