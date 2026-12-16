/**
 * Copyright 2022-2025 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForWindow
import com.kotlinorm.functions.bundled.exts.OrderedSetFunctions.percentileCont
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SqlModifierTest {
    private val scope = KTableForSelect<KPojo>()
    private val field = Field("amount", "amount", tableName = "sales")
    private val column = SqlExpr.Column(columnName = "amount")
    private val order = listOf(SqlOrderingItem(column, SqlOrdering.Desc))
    private val functions = KronosFunctionExpressions

    @Test
    fun modifierStubsPreserveTheReceiverWithoutEvaluatingFilter() {
        with(scope) {
            assertNull(groupConcat("a").orderBy(column, field).filter { error("not a Kotlin predicate") })
            val median: Double? = percentileCont(0.5).withinGroup(column)
            val rank: Int? = rowNumber().over { orderBy(column) }
            assertNull(median)
            assertNull(rank)
            assertEquals(42, 42.filter { false })
            assertEquals(SqlOrdering.Asc, column.asc().second)
            assertEquals(column, column.desc().first)
            assertEquals(SqlExpr.NumberLiteral("1"), "1".asc().first)
            assertEquals(SqlExpr.NullLiteral, null.desc().first)
        }
    }

    @Test
    fun filteredWindowKeepsAliasAndLeavesOriginalUnmodified() {
        val count = with(scope) { functions.call("count").alias("total") }
        val predicate = SqlExpr.BooleanLiteral(true)
        val window = SqlWindow(orderBy = order)
        val result = scope.applySqlModifiers(count, { addCondition(predicate); null }, emptyList(), emptyList(), window)
        val original = count.expr as SqlExpr.Function
        assertNull(original.filter)
        assertEquals(count.copy(expr = SqlExpr.Window(original.copy(filter = predicate), window)), result)
    }

    @Test
    fun filterRequiresBothExpressionAndParameterContext() {
        val count = functions.call("count")
        assertFailsWith<IllegalArgumentException> {
            scope.applySqlModifiers(count, { true }, emptyList(), emptyList(), null)
        }
        assertFailsWith<IllegalArgumentException> {
            scope.applySqlModifiers(count, {
                addCondition(bindParameter(field, 1))
                null
            }, emptyList(), emptyList(), null)
        }
    }

    @Test
    fun aggregateOrderAndWithinGroupHaveSeparateSlots() {
        val concat = functions.call("groupConcat", listOf(column))
        val median = functions.callArgs("percentileCont", listOf(0.5))
        val ordered = scope.applySqlModifiers(concat, null, order, emptyList(), null)
        val grouped = scope.applySqlModifiers(median, null, emptyList(), order, null)
        assertEquals((concat.expr as SqlExpr.Function).copy(orderBy = order), ordered.expr)
        assertEquals((median.expr as SqlExpr.Function).copy(withinGroup = order), grouped.expr)
    }

    @Test
    fun windowNormalizesFieldsFunctionsAndSortDirections() {
        val scope = KTableForWindow<KPojo>()
        val sum = functions.callArgs("sum", listOf(field))
        with(scope) {
            partitionBy(field, column, "true", null)
            orderBy(sum.desc(), column.asc(), field to null, "1", null)
        }
        assertEquals(listOf(column, column, SqlExpr.BooleanLiteral(true)), scope.partitionByItems)
        assertEquals(listOf(
            SqlOrderingItem(sum.expr, SqlOrdering.Desc),
            SqlOrderingItem(column, SqlOrdering.Asc),
            SqlOrderingItem(column, SqlOrdering.Asc),
            SqlOrderingItem(SqlExpr.NumberLiteral("1"), SqlOrdering.Asc)
        ), scope.orderByItems)
    }

    @Test
    fun windowArgumentsRestoreQualificationAfterFailure() {
        val window = SqlWindow(partitionBy = listOf(column))
        val qualified = SqlExpr.Column("sales", "amount")
        assertFailsWith<IllegalStateException> {
            functions.withQualifiedFieldArgs {
                val expected = functions.call("sum", listOf(qualified))
                assertEquals(expected.copy(expr = SqlExpr.Window(expected.expr, window)),
                    functions.callWindowArgs("sum", listOf(field), window))
                error("abort query")
            }
        }
        assertEquals(functions.call("sum", listOf(column)), functions.callWindowArgs("sum", listOf(field)))
        assertEquals(functions.call("count"), functions.callWindowArgs("count"))
        assertEquals(functions.call("count"), functions.callArgs("count"))
    }

    @Test
    fun customFunctionArgumentsRetainSqlLiteralKinds() {
        val nested = functions.call("count")
        val args = listOf(column, nested, null, "a", true, 3, 'x', SqlOrdering.Desc)
        val expected = listOf(column, nested.expr, SqlExpr.NullLiteral, SqlExpr.StringLiteral("a"),
            SqlExpr.BooleanLiteral(true), SqlExpr.NumberLiteral("3"), SqlExpr.StringLiteral("x"),
            SqlExpr.StringLiteral(SqlOrdering.Desc.toString()))
        assertEquals(functions.call("custom", expected), functions.callArgs("custom", args))
    }
}
