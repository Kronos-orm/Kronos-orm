package com.kotlinorm.beans.dsl

import com.kotlinorm.enums.NoValueStrategyType
import com.kotlinorm.functions.compiledElementMatch
import com.kotlinorm.functions.compiledMappedCondition
import com.kotlinorm.functions.compiledNegativePredicate
import com.kotlinorm.functions.compiledRawCondition
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.utils.codec.PreparedValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompiledConditionTest {
    private val scope = KTableForCondition<KPojo>()
    private val field = Field("user_name", "name", tableName = "people")
    private val column = SqlExpr.Column("people", "user_name")
    private val expression = KronosFunctionExpr(SqlExpr.Coalesce(listOf(column, SqlExpr.StringLiteral(""))), "display")

    @Test
    fun negatedFunctionComparisonsKeepTheirOriginalBoundName() {
        assertComparison("GT", SqlBinaryOperator.LessThanEqual, "displayMin")
        assertComparison("GT_EQ", SqlBinaryOperator.LessThan, "displayMin@1")
        assertComparison("LT", SqlBinaryOperator.GreaterThanEqual, "displayMax")
        assertComparison("LT_EQ", SqlBinaryOperator.GreaterThan, "displayMax@1")
    }

    private fun assertComparison(kind: String, operator: SqlBinaryOperator, parameter: String) {
        val actual = compiledNegativePredicate(scope, kind, expression, 10)
        val expected = SqlExpr.Binary(expression.expr, operator, SqlExpr.Parameter(SqlParameter.Named(parameter)))
        assertEquals(expected, actual)
        assertEquals(10, scope.parameterValues[parameter])
    }

    @Test
    fun negatedElementMatchersEscapeLiteralWildcards() {
        assertPattern("NOT_STARTS", "name", "a\\_%")
        assertPattern("NOT_ENDS", "name@1", "%a\\_")
        assertPattern("NOT_CONTAINS", "name@2", "%a\\_%")
    }

    private fun assertPattern(kind: String, parameter: String, expected: String) {
        val predicate = compiledElementMatch(scope, field, kind)
        val like = assertIs<SqlExpr.Like>(predicate("a_"))
        assertTrue(like.withNot)
        assertEquals(column, like.expr)
        assertEquals(SqlExpr.Parameter(SqlParameter.Named(parameter)), like.pattern)
        assertEquals(expected, assertIs<PreparedValue>(scope.parameterValues[parameter]).value)
    }

    @Test
    fun negativeMembershipUsesEmptySetIdentityWithoutBinding() {
        assertEquals(SqlExpr.BooleanLiteral(true), compiledNegativePredicate(scope, "IN", field, emptyList<Int>()))
        assertNull(compiledNegativePredicate(scope, "IN", null, listOf(1)))
        assertTrue(scope.parameterValues.isEmpty())
    }

    @Test
    fun unknownCompiledOperatorsAreRejected() {
        assertFailsWith<IllegalStateException> { compiledNegativePredicate(scope, "UNKNOWN", field, 1) }
        assertFailsWith<IllegalStateException> { compiledMappedCondition(scope, listOf(1), "XOR") { null } }
    }

    @Test
    fun rawConditionsPreserveSqlNodesAndDistinguishLiterals() {
        assertEquals(expression.expr, compiledRawCondition(scope, expression))
        assertEquals(SqlExpr.UnsafeRaw("active"), compiledRawCondition(scope, "active"))
        assertEquals(SqlExpr.StringLiteral("12"), compiledRawCondition(scope, 12))
        assertEquals(SqlExpr.BooleanLiteral(false), scope.rawConditionExpr(null, null, true, true))
        assertEquals(SqlExpr.BooleanLiteral(true), compiledRawCondition(scope, true))
        assertNull(compiledRawCondition(scope, null))
        assertTrue(scope.parameterValues.isEmpty())
    }

    @Test
    fun missingOperandsCannotProduceDanglingPredicates() {
        assertNull(scope.likeConditionExpr(null, null, false, "a"))
        assertNull(scope.containsConditionExpr(null, null, false, "a"))
        assertNull(scope.regexpConditionExpr(null, null, false, "a"))
        assertNull(scope.betweenConditionExpr(null, null, false, 1..2))
        assertNull(scope.isNullConditionExpr(null, null, false, null))
        assertNull(scope.equalConditionExpr(null, null, false, 1))
        assertTrue(scope.parameterValues.isEmpty())
    }

    @Test
    fun expressionOperandsDoNotRequireAField() {
        assertEquals(SqlExpr.Like(column, expression.expr), scope.likeConditionExpr(null, column, false, expression))
        assertEquals(SqlExpr.Like(column, column), scope.likeConditionExpr(null, column, false, field))
        assertEquals(SqlExpr.Like(column, column), scope.likeConditionExpr(null, column, false, column))
        assertTrue(scope.parameterValues.isEmpty())
    }

    @Test
    fun literalPatternsHonorTheExplicitMissingValuePolicy() {
        fun condition(strategy: NoValueStrategyType) =
            scope.startsWithConditionExpr(null, column, true, null, noValueStrategyType = strategy)
        assertEquals(SqlExpr.BooleanLiteral(true), condition(NoValueStrategyType.True))
        assertEquals(SqlExpr.BooleanLiteral(false), condition(NoValueStrategyType.False))
        assertEquals(SqlExpr.Binary(column, SqlBinaryOperator.Is(true), SqlExpr.NullLiteral), condition(NoValueStrategyType.JudgeNull))
        assertNull(condition(NoValueStrategyType.Ignore))
    }

    @Test
    fun mappedConditionsDropAbsentElementsBeforeJoining() {
        val values = listOf(true, null, false)
        val yes = SqlExpr.BooleanLiteral(true)
        val no = SqlExpr.BooleanLiteral(false)
        fun condition(kind: String) = compiledMappedCondition(scope, values, kind) { compiledRawCondition(scope, it) }
        assertEquals(SqlExpr.Binary(yes, SqlBinaryOperator.And, no), condition("AND"))
        assertEquals(SqlExpr.Binary(yes, SqlBinaryOperator.Or, no), condition("OR"))
        assertEquals(no, compiledMappedCondition(scope, values, "AND") { null })
    }

    @Test
    fun collisionSkipsExistingParameterSuffixes() {
        scope.parameterValues["name"] = "original"
        scope.parameterValues["name@1"] = "prior"
        assertEquals(SqlExpr.Parameter(SqlParameter.Named("name@2")), scope.bindParameter(field, "new"))
        assertEquals("prior", scope.parameterValues["name@1"])
        assertEquals("new", scope.parameterValues["name@2"])
    }

    @Test
    fun characterRangesProduceStringLiteralsWithoutParameters() {
        val expected = SqlExpr.Between(column, SqlExpr.StringLiteral("a"), SqlExpr.StringLiteral("z"), true)
        assertEquals(expected, scope.betweenConditionExpr(null, column, true, 'a'..'z'))
        assertNull(scope.betweenConditionExpr(field, null, false, "not a range"))
        assertTrue(scope.parameterValues.isEmpty())
    }
}
