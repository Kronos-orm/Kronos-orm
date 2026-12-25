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
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForWindow
import com.kotlinorm.functions.bundled.exts.OrderedSetFunctions.percentileCont
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlWindow
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertNotSame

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

    /** Simulate repeated calls to one compiled FILTER site across independent query scopes. */
    private fun filteredCount(value: Int, target: SqlSlotBindings): SqlExpr {
        val select = KTableForSelect<KPojo>()
        select.projectionSlots = target
        val modifiers = compiledModifiers(select, functions.call("count"), "over")
        val condition = compiledAggregateCondition(select)
        val parameter = condition.bindCompiledSlot("aggregate_amount", 0, value, field, null, null)
        condition.addCondition(SqlExpr.Binary(column, SqlBinaryOperator.GreaterThan, parameter))
        compiledModifierPredicate(modifiers, condition)
        return compiledModifiedFunction(modifiers, "filtered_count").expr
    }

    /** Matching statements share the tree. Two filters within one statement need separate bindings. */
    @Test
    fun cachedFilterRebindsEveryInvocationAndSeparatesSameQueryOccurrences() {
        val first = SqlSlotBindings()
        val next = SqlSlotBindings()
        val slot = SqlParameter.SlotRef("aggregate_amount", 0)
        val original = filteredCount(10, first)
        assertSame(original, filteredCount(20, next))
        assertEquals(10, first.binding(slot, 0).value)
        assertEquals(20, next.binding(slot, 0).value)
        assertSame(field, next.binding(slot, 0).field)

        // Import a second filter into the same query and read its actual rewritten slot.
        val another = filteredCount(30, next) as SqlExpr.Window
        val comparison = (another.expr as SqlExpr.Function).filter as SqlExpr.Binary
        val secondSlot = (comparison.right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
        assertEquals(30, next.binding(secondSlot, 0).value)
        assertEquals(20, next.binding(slot, 0).value)
    }

    /** Resolve named parameters before lookup, even when the merged SQL shape is unchanged. */
    @Test
    fun namedFilterStillInvokesQueryBinderOnHit() {
        val values = mutableListOf<Any?>()
        scope.bindAggregateFilter = { predicate, parameters, _ ->
            values.add(parameters.values.single())
            predicate
        }
        fun aggregate(value: Int): SqlExpr {
            val condition = compiledAggregateCondition(scope)
            val parameter = condition.bindParameter(field, value)
            condition.addCondition(SqlExpr.Binary(column, SqlBinaryOperator.Equal, parameter))
            val modifiers = compiledModifiers(scope, functions.call("count"), "")
            compiledModifierPredicate(modifiers, condition)
            return compiledModifiedFunction(modifiers, "filter_named").expr
        }
        assertSame(aggregate(100), aggregate(200))
        assertEquals(listOf<Any?>(100, 200), values)
    }

    /** Raw literal values can originate in arbitrary Kotlin callbacks and must remain local. */
    @Test
    fun unclassifiedFilterBypassesCache() {
        fun filtered(): SqlExpr {
            val modifiers = compiledModifiers(scope, functions.call("count"), "")
            val condition = compiledAggregateCondition(scope)
            condition.addCondition(SqlExpr.BooleanLiteral(true))
            compiledModifierPredicate(modifiers, condition)
            return compiledModifiedFunction(modifiers, "filter_runtime").expr
        }
        assertNotSame(filtered(), filtered())
    }

    /** Clause identity, direction, and the source qualifier all contribute to the cache key. */
    @Test
    fun modifierShapesKeepOrderingAndQualifiedFieldsSeparate() {
        fun ordered(clause: String, direction: String): SqlExpr {
            val modifiers = compiledModifiers(scope, functions.call("groupConcat"), "")
            compiledModifierItem(modifiers, clause, direction, field)
            return compiledModifiedFunction(modifiers, "modifier_order").expr
        }
        val ascending = ordered("orderBy", "asc")
        assertSame(ascending, ordered("orderBy", "asc"))
        assertNotSame(ascending, ordered("orderBy", "desc"))
        assertNotSame(ascending, ordered("withinGroup", "asc"))
        val qualified = functions.withQualifiedFieldArgs { ordered("orderBy", "asc") } as SqlExpr.Function
        assertEquals(SqlExpr.Column("sales", "amount"), qualified.orderBy.single().expr)
    }

    /** The cached and ordinary substring paths must expose the same implicit projection label. */
    @Test
    fun cachedSubstringPreservesSqlNameAndIndexConversion() {
        val text = Field("name", "name", tableName = "sales")
        val ordinary = compiledFunction("kotlin.substringRange", text, 1, 5)
        val cached = compiledCachedFunction("substring_index", "kotlin.substringRange", text, 1, 5)
        assertEquals(ordinary.expr, cached)
        assertSame(cached, compiledCachedFunction("substring_index", "kotlin.substringRange", text, 1, 5))
    }

    /** A standalone callback has no execution scope. Its literal result cannot enter the cache. */
    @Test
    fun standaloneCaptureKeepsOuterAndInnerExpressionsLocal() {
        val site = compiledProjectionSite(scope, "nested")
        val suffix = compiledProjectionSlot(scope, "suffix", "private", typeOf<String>())
        fun nested() = compiledCachedFunction(site, "upper", compiledCachedFunction(site, "concat", field, suffix))
        assertEquals("", site)
        assertNotSame(nested(), nested())
    }

    /** Each query owns its runtime slot. Null changes the expression shape without adding a binding. */
    @Test
    fun projectionSlotsReuseNestedSyntaxAndKeepSourceTypes() {
        fun nested(value: String?, slots: SqlSlotBindings): SqlExpr {
            scope.projectionSlots = slots
            val suffix = compiledProjectionSlot(scope, "suffix", value, typeOf<String?>())
            val inner = compiledCachedFunction("inner", "concat", field, suffix)
            return compiledCachedFunction("outer", "upper", inner)
        }
        val one = SqlSlotBindings()
        val two = SqlSlotBindings()
        val missing = SqlSlotBindings()
        val first = nested("one", one)
        assertSame(first, nested("two", two))
        assertNotSame(first, nested(null, missing))
        assertEquals(true, missing.isEmpty)
        val ref = SqlParameter.SlotRef("suffix", 0)
        assertEquals("one", one.binding(ref, 0).value)
        assertEquals("two", two.binding(ref, 0).value)
        assertEquals(typeOf<String?>(), two.binding(ref, 0).sourceType)
    }
}
