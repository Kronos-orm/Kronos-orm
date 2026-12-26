/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.functions.compiledConstructorInt
import com.kotlinorm.functions.compiledConstructorLong
import com.kotlinorm.functions.compiledConstructorNullableInt
import com.kotlinorm.functions.compiledConstructorNullableLong
import com.kotlinorm.functions.compiledConstructorNullableString
import com.kotlinorm.functions.compiledConstructorString
import com.kotlinorm.functions.compiledConstructorValue
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ConstructorArgumentBoundaryTest : MysqlTestBase() {
    @Test
    fun generatedReadersUseOneBasedPositionsAndPreserveNullableTypes() {
        val values = listOf<Any?>(4, null, 4_000_000_000L, null, "", null, listOf("a", null))
        val requested = mutableListOf<Pair<Int, KType>>()
        val row = object : KronosRow() {
            override val rowNumber = 0
            override fun get(label: String, targetType: KType): Any? = error("Unexpected label $label")
            override fun get(position: Int, targetType: KType): Any? {
                requested.add(position to targetType)
                return values[position - 1]
            }
        }
        val mapped = listOf<Any?>(
            compiledConstructorInt(row, 1), compiledConstructorNullableInt(row, 2),
            compiledConstructorLong(row, 3), compiledConstructorNullableLong(row, 4),
            compiledConstructorString(row, 5), compiledConstructorNullableString(row, 6),
            compiledConstructorValue<List<String?>>(row, 7)
        )
        assertEquals(values, mapped)
        assertEquals(
            listOf(
                1 to typeOf<Int>(), 2 to typeOf<Int?>(), 3 to typeOf<Long>(), 4 to typeOf<Long?>(),
                5 to typeOf<String>(), 6 to typeOf<String?>(), 7 to typeOf<List<String?>>()
            ),
            requested
        )
    }

    /** One duplicate forces the general projection path. A later reserved alias must survive. */
    @Test
    fun duplicateArgumentLabelsKeepThePhysicalPrefixAndAggregatePositions() {
        val items = constructorColumns(
            "id" to physicalColumn("key", "id"),
            "name" to physicalColumn("key", "name"),
            "id" to constructorAggregate("max", "id", "maximum"),
            "id" to physicalColumn("key_1", "id")
        )
        val query = SubqueryUser().selectConstructorColumns(
            items, { "unused" }, typeOf<KPojo>(), typeOf<KPojo?>(), typeOf<String>()
        )
        assertNull(query.query.context.physicalSelection)
        val statement = query.toSqlQuery(SampleMysqlJdbcWrapper()) as SqlQuery.Select
        val expressions = statement.select.map { it as SqlSelectItem.Expr }
        assertEquals(listOf("key", "key_2", "maximum", "key_1"), expressions.map { it.metadata?.outputName })
        assertEquals(listOf("id", "name", null, "id"), expressions.map { (it.expr as? SqlExpr.Column)?.columnName })
        assertEquals(listOf(SqlExpr.Column(columnName = "id")), (expressions[2].expr as SqlExpr.Function).args)
    }

    /** A cached unary aggregate must resolve a stale column and the current qualifier per invocation. */
    @Test
    fun correctingAnAggregateColumnUpdatesOnlyTheCurrentConstructor() {
        val aggregate = constructorAggregate("max", "old_column", "maximum")
        val inputs = constructorColumns("id" to aggregate)
        fun capture(): SqlSelectItem.Expr {
            val clause = SubqueryUser().selectConstructorColumns(
                inputs, { 0 }, typeOf<KPojo>(), typeOf<KPojo?>(), typeOf<Int>(), null
            )
            return requireNotNull(clause.query.context.physicalSelection).items.single()
        }
        val qualified = KronosFunctionExpressions.withQualifiedFieldArgs { capture() }
        val plain = capture()
        assertSame(qualified.expr, qualified.metadata?.expression)
        assertSame(plain.expr, plain.metadata?.expression)
        assertEquals(
            listOf(SqlExpr.Column("tb_subquery_user", "id")),
            (qualified.expr as SqlExpr.Function).args
        )
        assertEquals(listOf(SqlExpr.Column(columnName = "id")), (plain.expr as SqlExpr.Function).args)
        assertEquals(listOf(SqlExpr.Column(columnName = "old_column")), (aggregate.expr as SqlExpr.Function).args)
    }
}
