package com.kotlinorm.orm.sql

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.functions.compiledCachedFunction
import com.kotlinorm.functions.compiledProjectExpression
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.functions.compiledCachedBinary
import com.kotlinorm.functions.compiledCachedBetween
import com.kotlinorm.functions.compiledCachedCase
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertFailsWith

class CompiledSqlAstCacheTest {
    @Test
    fun exactCallSiteAndShapeReuseTheSameNodeWithoutCallingFactoryAgain() {
        val site = "cache_identity_001"
        val builds = AtomicInteger()
        val first = compiledSqlAst(site, "predicate:gt") {
            builds.incrementAndGet()
            SqlExpr.BooleanLiteral(true)
        }
        val second = compiledSqlAst(site, "predicate:gt") {
            builds.incrementAndGet()
            SqlExpr.BooleanLiteral(false)
        }

        assertSame(first, second)
        assertEquals(1, builds.get())
    }

    @Test
    fun differentRuntimeShapesBuildIndependentAstNodes() {
        val site = "cache_shape_002"
        val builds = AtomicInteger()
        val included = compiledSqlAst(site, "optional:included") {
            builds.incrementAndGet()
            SqlExpr.BooleanLiteral(true)
        }
        val omitted = compiledSqlAst(site, "optional:omitted") {
            builds.incrementAndGet()
            SqlExpr.BooleanLiteral(false)
        }

        assertNotSame(included, omitted)
        assertEquals(2, builds.get())
    }

    @Test
    fun changingExecutionValuesOnlyAppendsBindingsAndKeepsCachedTreeIdentity() {
        val site = "cache_values_004"
        val slot = SqlParameter.SlotRef(site, 0)
        val bindings = SqlSlotBindings()
        var builds = 0
        val first = compiledSqlAst(site, "predicate:gt") {
            builds++
            SqlExpr.Parameter(slot)
        }
        bindings.bind(slot, SqlSlotBinding(value = 18, field = null))
        val second = compiledSqlAst(site, "predicate:gt") {
            builds++
            SqlExpr.Parameter(slot)
        }
        bindings.bind(slot, SqlSlotBinding(value = 21, field = null))

        assertSame(first, second)
        assertEquals(1, builds)
        assertEquals(18, bindings.binding(slot, 0).value)
        assertEquals(21, bindings.binding(slot, 1).value)
    }

    @Test
    fun mergedClauseAndSubquerySlotsRetainTheirCompositionOrder() {
        val site = "slot_scope_merge_test"
        val slot = SqlParameter.SlotRef(site, 0)
        val clauseBindings = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(value = 11, field = null))
        }
        val nestedBindings = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(value = 29, field = null))
        }
        val planBindings = SqlSlotBindings().apply {
            merge(clauseBindings)
            merge(nestedBindings)
        }

        assertEquals(11, planBindings.binding(slot, 0).value)
        assertEquals(29, planBindings.binding(slot, 1).value)
        assertEquals(11, planBindings.snapshot().getValue(slot)[0].value)
        assertEquals(29, planBindings.snapshot().getValue(slot)[1].value)
    }

    @Test
    fun simultaneousFirstUseBuildsOneLiveEntry() {
        val site = "cache_concurrent_003"
        val workers = 8
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val builds = AtomicInteger()
        val executor = Executors.newFixedThreadPool(workers)
        try {
            val futures = List(workers) {
                executor.submit<SqlExpr> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    compiledSqlAst(site, "predicate:eq") {
                        builds.incrementAndGet()
                        Thread.sleep(20)
                        SqlExpr.BooleanLiteral(true)
                    }
                }
            }
            check(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, builds.get())
            results.drop(1).forEach { assertSame(results.first(), it) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun scalarComparisonUsesDistinctRuntimeShapesWithoutCandidateNodes() {
        val site = "scalar_comparison_cache_test"
        val slot = SqlParameter.SlotRef(site, 0)
        val equal = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.Equal, isNull = false
        )
        val equalAgain = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.Equal, isNull = false
        )
        val isNull = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.Equal, isNull = true
        )
        val otherTable = CompiledSqlAstCache.scalarComparison(
            site, 101L, "accounts", "age", SqlBinaryOperator.Equal, isNull = false
        )
        val notEqual = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.NotEqual, isNull = false
        )
        val isNotNull = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.NotEqual, isNull = true
        )
        val lessThanNull = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.LessThan, isNull = true
        )
        val functionComparison = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.GreaterThan, isNull = false,
            functionName = "length"
        )
        val anotherFunctionComparison = CompiledSqlAstCache.scalarComparison(
            site, 101L, "users", "age", SqlBinaryOperator.GreaterThan, isNull = false,
            functionName = "lower"
        )

        assertSame(equal, equalAgain)
        assertNotSame(equal, isNull)
        assertNotSame(equal, otherTable)
        assertNotSame(equal, notEqual)
        assertNotSame(functionComparison, anotherFunctionComparison)
        assertEquals(SqlExpr.Parameter(slot), equal.right)
        assertEquals(SqlExpr.NullLiteral, isNull.right)
        assertEquals(SqlBinaryOperator.Is(withNot = true), isNotNull.operator)
        assertEquals(SqlExpr.NullLiteral, isNotNull.right)
        assertEquals(SqlBinaryOperator.LessThan, lessThanNull.operator)
        assertEquals(SqlExpr.Parameter(slot), lessThanNull.right)
        assertEquals("LENGTH", (functionComparison.left as SqlExpr.Function).name.last)
        assertEquals("LOWER", (anotherFunctionComparison.left as SqlExpr.Function).name.last)
    }

    /**
     * The same comparison can run twice in one callback. Its second use must move
     * to slot one without modifying the canonical predicate or another scope.
     */
    @Test
    fun repeatedComparisonRebasesOnlyTheLocalPlaceholder() {
        val field = Field("id", "id")
        fun KTableForCondition<KPojo>.read(value: Int) = compiledScalarComparison(
            "range_slot", 1L, SqlBinaryOperator.GreaterThan, field, value, null, null
        ) as SqlExpr.Binary

        val first = KTableForCondition<KPojo>()
        val original = first.read(10)
        val repeated = first.read(20)
        val next = KTableForCondition<KPojo>()
        assertSame(original, next.read(30))
        val slot = (original.right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
        val moved = (repeated.right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
        assertEquals(0, slot.slotId)
        assertEquals(slot.copy(slotId = 1), moved)
        assertSame(slot, next.compiledSqlSlots.snapshot().keys.single())
        assertEquals(10, first.compiledSqlSlots.binding(slot, 0).value)
        assertEquals(20, first.compiledSqlSlots.binding(moved, 0).value)
        assertEquals(30, next.compiledSqlSlots.binding(slot, 0).value)
    }

    /** Equality to null has no slot, even when the caller uses the sign bit of the shape code. */
    @Test
    fun nullComparisonStillChecksTheSiteAndKeepsASeparateShape() {
        fun predicate(site: String, isNull: Boolean) = CompiledSqlAstCache.scalarComparison(
            site, Long.MIN_VALUE, "users", "id", SqlBinaryOperator.Equal, isNull
        )
        val site = "nullable_slot"
        val bound = predicate(site, false)
        val absent = predicate(site, true)
        assertEquals(SqlExpr.NullLiteral, absent.right)
        assertEquals(SqlExpr.Parameter(SqlParameter.SlotRef(site, 0)), bound.right)
        assertFailsWith<IllegalArgumentException> { predicate("invalid-site", true) }
        assertFailsWith<IllegalArgumentException> { predicate("invalid-site", false) }
    }

    @Test
    fun functionExpressionCacheKeysTheCompleteNestedOperandShape() {
        val site = "function_expression_shape_test"
        val column = SqlExpr.Column(tableName = "users", columnName = "name")
        val nested = SqlExpr.Function(SqlIdentifier.of("TRIM"), args = listOf(column))
        var builds = 0

        val first = CompiledSqlAstCache.functionExpression(site, "LOWER", listOf(nested)) {
            builds++
            SqlExpr.Function(SqlIdentifier.of("LOWER"), args = listOf(nested))
        }
        val sameShape = CompiledSqlAstCache.functionExpression(site, "LOWER", listOf(nested)) {
            builds++
            error("An exact function shape must reuse its immutable AST")
        }
        val changedColumn = CompiledSqlAstCache.functionExpression(
            site,
            "LOWER",
            listOf(SqlExpr.Function(SqlIdentifier.of("TRIM"), args = listOf(SqlExpr.Column("users", "nickname"))))
        ) {
            builds++
            SqlExpr.Function(
                SqlIdentifier.of("LOWER"),
                args = listOf(SqlExpr.Function(SqlIdentifier.of("TRIM"), args = listOf(SqlExpr.Column("users", "nickname"))))
            )
        }

        assertSame(first, sameShape)
        assertNotSame(first, changedColumn)
        assertEquals(2, builds)
    }

    @Test
    fun cachedExpressionHelpersRetainSqlOperatorAndCaseSemantics() {
        val column = SqlExpr.Column(tableName = "users", columnName = "age")
        val coalesce = compiledCachedBinary("cached_coalesce_test", "COALESCE", column, SqlExpr.StringLiteral("guest"))
        val coalesceAgain = compiledCachedBinary("cached_coalesce_test", "COALESCE", column, SqlExpr.StringLiteral("guest"))
        val between = compiledCachedBetween("cached_between_test", "NOT_BETWEEN", column, SqlExpr.NumberLiteral("18"), SqlExpr.NumberLiteral("65"))
        val case = compiledCachedCase(
            "cached_case_test",
            SqlExpr.Binary(column, SqlBinaryOperator.GreaterThan, SqlExpr.NumberLiteral("18")),
            SqlExpr.StringLiteral("adult"),
            SqlExpr.StringLiteral("minor")
        )

        assertSame(coalesce, coalesceAgain)
        assertEquals(SqlExpr.Coalesce(listOf(column, SqlExpr.StringLiteral("guest"))), coalesce)
        assertEquals(true, (between as? SqlExpr.Between)?.withNot)
        val caseExpr = case as? SqlExpr.Case
        assertEquals(1, caseExpr?.branches?.size)
        assertEquals(SqlExpr.StringLiteral("minor"), caseExpr?.default)
    }

    @Test
    fun parameterSlotHasANodeKindTagSeparateFromOrdinaryShapeCodes() {
        val site = "parameter_slot_kind_001"
        val ordinary = CompiledSqlAstCache.getOrBuild(site, 0L, null, "") {
            SqlExpr.BooleanLiteral(true)
        }

        val slot = CompiledSqlAstCache.parameterSlot(site, 0)

        assertNotSame<SqlExpr>(ordinary, slot)
        assertEquals(SqlExpr.Parameter(SqlParameter.SlotRef(site, 0)), slot)
        assertFailsWith<IllegalArgumentException> {
            CompiledSqlAstCache.parameterSlot("invalid-callsite!", 0)
        }
    }

    /** A cache hit reuses the complete result. Alias changes stay on a query-local copy. */
    @Test
    fun nestedScalarSyntaxRemainsIndependentOfProjectionAliases() {
        val column = SqlExpr.Column("users", "name")
        val nested = compiledCachedFunction("cached_trim", "trim", column)
        val original = compiledCachedFunction("cached_upper", "upper", nested)
        val table = KTableForSelect<KPojo>()
        compiledProjectExpression(table, original, "display")
        compiledProjectExpression(table, original, "other")
        assertSame(nested, compiledCachedFunction("cached_trim", "trim", column))
        assertSame(original, compiledCachedFunction("cached_upper", "upper", nested))
        val projections = table.selectItems.map { it as SqlSelectItem.Expr }
        assertEquals(listOf<String?>("display", "other"), projections.map { it.alias })
        assertSame(original, projections[0].expr)
        assertSame(original, projections[1].expr)
    }

    /** Both operand count and wide vararg tails are semantic, even at one compiler site. */
    @Test
    fun scalarResultChecksAllOperandsBeforeReuse() {
        val column = SqlExpr.Column("users", "age")
        val wide = compiledCachedFunction("wide", "concat", column, "-", column, "one")
        assertSame(wide, compiledCachedFunction("wide", "concat", column, "-", column, "one"))
        assertNotSame(wide, compiledCachedFunction("wide", "concat", column, "-", column, "two"))
        assertNotSame(wide, compiledCachedFunction("wide", "concat", column, "-", column))
        val range = compiledCachedBetween("check_age", "BETWEEN", column, 18, 65)
        assertSame(range, compiledCachedBetween("check_age", "BETWEEN", column, 18, 65))
        val branch = compiledCachedCase("age_group", range, "yes", "no")
        assertSame(branch, compiledCachedCase("age_group", range, "yes", "no"))
        val binary = compiledCachedBinary("age_default", "COALESCE", column, 0)
        assertSame(binary, compiledCachedBinary("age_default", "COALESCE", column, 0))
    }

    /** The same compiler site may see a different alias, derived source or sorting consumer. */
    @Test
    fun projectedUnaryNodeIncludesFinalLabelAndSource() {
        val site = "unary_projection"
        fun projection(table: String, alias: String) =
            CompiledSqlAstCache.projectedFunction(site, 1L, table, "name", "upper", alias)
        val item = projection("users", "label")
        assertSame(item, projection("users", "label"))
        assertSame(item.expr, item.metadata?.expression)
        assertEquals("label", item.metadata?.outputName)
        val other = projection("users", "other")
        assertNotSame(item, other)
        assertSame(item.expr, other.expr)
        assertSame(item.expr, other.metadata?.expression)
        assertEquals("other", other.metadata?.outputName)
        assertEquals("label", item.alias)
        assertSame(other, projection("users", "other"))
        assertSame(item.expr, projection("users", "label").expr)
        val derived = projection("derived", "label")
        assertNotSame(item, derived)
        assertEquals(SqlExpr.Column("derived", "name"), (derived.expr as SqlExpr.Function).args.single())
        val sorted = CompiledSqlAstCache.function(site, 1L, "users", "name", "upper")
        assertSame(item.expr, sorted)
        val orderFirst = CompiledSqlAstCache.function(site, 1L, "members", "name", "upper")
        assertSame(orderFirst, projection("members", "display").expr)
    }
}
