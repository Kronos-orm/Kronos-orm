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
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE", "UNUSED", "UnusedReceiverParameter")

package com.kotlinorm.beans.dsl

import com.kotlinorm.annotations.UnsafeCondition
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.NoValueStrategyType
import com.kotlinorm.functions.SqlAggregateScope
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.SelectOrderItem
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlQuantifiedComparisonOperator
import com.kotlinorm.syntax.expr.SqlSubqueryQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.utils.codec.PreparedValue
import com.kotlinorm.utils.codec.PreparedValueKind
import com.kotlinorm.utils.DEFAULT_LIKE_ESCAPE
import com.kotlinorm.utils.escapeLikeLiteral
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.KronosFunctionExpressions
import kotlin.jvm.JvmName
import kotlin.reflect.KType
import kotlin.reflect.typeOf

private const val EXPANDED_PARAMETER_CAPACITY = 4

/**
 * kTableForCondition
 *
 * DSL Class of Kronos, which the compiler plugin use to generate the `where` code.
 *
 * @param T the type of the table
 */
open class KTableForCondition<T : KPojo>(
    val sourceBinding: SourceBinding? = null
) : SqlAggregateScope {
    // SELECT replaces the source snapshot before invoking the callback. Other DSL receivers
    // retain a stable, mutable default map when they actually ask for one.
    private var sourceSnapshot: MutableMap<String, Any?>? = null
    var sourceValues: MutableMap<String, Any?>
        get() = sourceSnapshot ?: mutableMapOf<String, Any?>().also { sourceSnapshot = it }
        set(value) { sourceSnapshot = value }
    var operationType: KOperationType = KOperationType.SELECT
    var sqlExpr: SqlExpr? = null
    // Compiled comparisons use slots exclusively. Allocate the named namespace only on
    // access, including when callers edit the exposed maps inside the callback.
    private var namedValues: MutableMap<String, Any?>? = null
    private var namedFields: MutableMap<String, Field>? = null
    /** Direct SELECT imports consume these in order without creating temporary maps. */
    internal class CapturedParameter(val name: String, val value: Any?, val field: Field)
    internal var firstParameter: CapturedParameter? = null
        private set
    internal var secondParameter: CapturedParameter? = null
        private set

    val parameterValues: MutableMap<String, Any?>
        get() {
            firstParameter?.let(::expandParameters)
            return namedValues ?: mutableMapOf<String, Any?>().also { namedValues = it }
        }
    val parameterFields: MutableMap<String, Field>
        get() {
            firstParameter?.let(::expandParameters)
            return namedFields ?: mutableMapOf<String, Field>().also { namedFields = it }
        }
    internal val capturedValues: Map<String, Any?>
        get() = if (firstParameter != null) parameterValues else namedValues.orEmpty()
    internal val capturedFields: Map<String, Field>
        get() = if (firstParameter != null) parameterFields else namedFields.orEmpty()

    /** On a collision, wider predicate or public access, publish both mutable views together. */
    private fun expandParameters(first: CapturedParameter) {
        val values = LinkedHashMap<String, Any?>(EXPANDED_PARAMETER_CAPACITY)
        val fields = LinkedHashMap<String, Field>(EXPANDED_PARAMETER_CAPACITY)
        values[first.name] = first.value
        fields[first.name] = first.field
        secondParameter?.let {
            values[it.name] = it.value
            fields[it.name] = it.field
        }
        namedValues = values
        namedFields = fields
        firstParameter = null
        secondParameter = null
    }

    /** Runtime values for immutable syntax AST slots emitted by FIR. */
    internal val compiledSqlSlots = SqlSlotBindings()
    private var parameterNameCounter: MutableMap<String, Int>? = null

    /** A resolved callback can deliberately produce no predicate, for example through takeIf. */
    private var conditionWritten = false

    internal fun requireMutationCondition() {
        require(conditionWritten || sqlExpr != null) {
            "The write filter did not produce a SQL condition. Use a supported Kronos predicate."
        }
    }

    fun addCondition(expr: SqlExpr?) {
        conditionWritten = true
        if (expr == null) return
        sqlExpr = combineOperands(sqlExpr, SqlBinaryOperator.And, expr)
    }

    fun column(field: Field, tableName: String? = field.tableName): SqlExpr =
        field.toSourceColumn(sourceBinding, tableName)

    fun bindParameter(
        field: Field,
        value: Any?,
        baseName: String = field.parameterBaseName(),
        expandAsList: Boolean = false
    ): SqlExpr {
        val name = recordParameter(field, value, baseName)
        return SqlExpr.Parameter(SqlParameter.Named(name), expandAsList = expandAsList)
    }

    /** Keep values and Codec metadata in this scope even when the named parameter node is shared. */
    private fun recordParameter(field: Field, value: Any?, baseName: String): String {
        // Keep distinct names in encounter order. Repeated names need the normal
        // suffix allocator even if there are only two values.
        if (namedValues == null && namedFields == null && operationType == KOperationType.SELECT) {
            val first = firstParameter
            if (first == null) {
                firstParameter = CapturedParameter(baseName, value, field)
                return baseName
            }
            if (secondParameter == null && baseName != first.name) {
                secondParameter = CapturedParameter(baseName, value, field)
                return baseName
            }
        }
        val name = allocateParameterName(baseName)
        parameterValues[name] = value
        parameterFields[name] = field
        return name
    }

    /** Reuse the same Min and Max suffixes as scope-built comparisons. */
    internal fun recordComparisonParameter(field: Field, value: Any, operator: SqlBinaryOperator): String =
        recordParameter(field, value, field.comparisonParameterBaseName(operator))

    /** Match the general path's names even when a negated ordering uses the opposite operator. */
    internal fun recordComparisonParameter(field: Field, value: Any, kind: String): String {
        val suffix = when (kind) {
            "GT", "GT_EQ" -> "Min"
            "LT", "LT_EQ" -> "Max"
            else -> ""
        }
        return recordParameter(field, value, field.parameterBaseName(suffix))
    }

    /** Allocate a list expansion name before lookup so repeated uses keep independent values. */
    internal fun recordListParameter(field: Field, values: Any): String =
        recordParameter(field, values, field.listParameterBaseName())

    /**
     * Bind one execution value to a stable FIR-emitted slot without rebuilding its cached AST.
     *
     * The syntax node contains only the slot identity. The actual value, target field and
     * declared source metadata stay in this query-local scope, so repeated call-site executions
     * append independent values and preserve Codec dispatch for value classes.
     */
    internal fun bindCompiledSlot(
        callSiteId: String,
        slotId: Int,
        value: Any?,
        field: Field?,
        sourceType: KType?,
        sourceTypeInfo: StaticTypeInfo?,
        elementSourceType: KType? = null,
        elementSourceTypeInfo: StaticTypeInfo? = null,
        expandAsList: Boolean = false
    ): SqlExpr.Parameter {
        val slot = compiledSqlSlots.availableSlot(SqlParameter.SlotRef(callSiteId, slotId))
        compiledSqlSlots.bind(
            slot,
            SqlSlotBinding(value, field, sourceType, sourceTypeInfo, elementSourceType, elementSourceTypeInfo)
        )
        return SqlExpr.Parameter(slot, expandAsList)
    }

    /**
     * Bind a scalar comparison and reuse its immutable two-node AST shape. Dynamic source
     * identifiers are compared as separate cache-key fields, so a hit does not allocate a
     * candidate column, parameter or binary expression first.
     */
    internal fun compiledScalarComparison(
        callSiteId: String,
        shapeCode: Long,
        operator: SqlBinaryOperator,
        owner: KPojo,
        fieldName: String,
        value: Any?,
        sourceType: KType?,
        sourceTypeInfo: StaticTypeInfo?,
        functionName: String? = null
    ): SqlExpr {
        // Resolve the physical row before caching so repeated JOIN sources and outer
        // references use their own aliases, even when they share entity metadata.
        val field = compiledColumn(owner, fieldName)
        return compiledScalarComparison(
            callSiteId, shapeCode, operator, field, value, sourceType, sourceTypeInfo, functionName, false, null
        )
    }

    /** Compare a resolved Field while keeping its cached SQL tree independent of runtime values. */
    internal fun compiledScalarComparison(
        callSiteId: String,
        shapeCode: Long,
        operator: SqlBinaryOperator,
        field: Field,
        value: Any?,
        sourceType: KType?,
        sourceTypeInfo: StaticTypeInfo?,
        functionName: String? = null,
        paired: Boolean = false,
        candidate: SqlExpr? = null
    ): SqlExpr.Binary = compiledSqlSlots.bindScalarComparison(
        sourceBinding, callSiteId, shapeCode, operator, field, value, sourceType, sourceTypeInfo,
        functionName, paired, candidate
    )

    fun andExpr(children: List<SqlExpr?>): SqlExpr? =
        logicalExpr(SqlBinaryOperator.And, children)

    fun orExpr(children: List<SqlExpr?>): SqlExpr? =
        logicalExpr(SqlBinaryOperator.Or, children)

    @PublishedApi
    internal fun <Element> iterableAnyConditionExpr(
        values: Iterable<Element>,
        predicate: (Element) -> SqlExpr?,
        negated: Boolean
    ): SqlExpr =
        iterableConditionExpr(values, predicate, if (negated) SqlBinaryOperator.And else SqlBinaryOperator.Or)

    @PublishedApi
    internal fun <Element> iterableAllConditionExpr(
        values: Iterable<Element>,
        predicate: (Element) -> SqlExpr?,
        negated: Boolean
    ): SqlExpr =
        iterableConditionExpr(values, predicate, if (negated) SqlBinaryOperator.Or else SqlBinaryOperator.And)

    @PublishedApi
    internal fun <Element> iterableNoneConditionExpr(
        values: Iterable<Element>,
        predicate: (Element) -> SqlExpr?,
        negated: Boolean
    ): SqlExpr =
        iterableConditionExpr(values, predicate, if (negated) SqlBinaryOperator.Or else SqlBinaryOperator.And)

    /** Empty quantified input is deliberately false, including when all operands are absent. */
    private fun <Element> iterableConditionExpr(
        values: Iterable<Element>,
        predicate: (Element) -> SqlExpr?,
        operator: SqlBinaryOperator
    ): SqlExpr = combineConditions(values, operator, predicate) ?: SqlExpr.BooleanLiteral(false)

    /** Combine already evaluated children without a temporary pair, list or a dangling AND/OR. */
    internal fun combineOperands(left: SqlExpr?, operator: SqlBinaryOperator, right: SqlExpr?): SqlExpr? = when {
        left == null -> right
        right == null -> left
        else -> SqlExpr.Binary(left, operator, right)
    }

    /** Ordinary groups can disappear entirely when all their dynamic gates are closed. */
    private fun logicalExpr(operator: SqlBinaryOperator, children: List<SqlExpr?>): SqlExpr? =
        combineConditions(children, operator) { it }

    /**
     * Fold left in one traversal, keeping the same binding order as the callback.
     * The source may only produce one iterator. A null result omits the element,
     * never the remaining elements or the effects of evaluating their predicates.
     */
    private inline fun <Element> combineConditions(
        values: Iterable<Element>, operator: SqlBinaryOperator, predicate: (Element) -> SqlExpr?
    ): SqlExpr? {
        var result: SqlExpr? = null
        for (value in values) {
            result = combineOperands(result, operator, predicate(value))
        }
        return result
    }

    fun rawConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? {
        return when (value) {
            null -> null
            is SqlExpr -> value
            is Boolean -> SqlExpr.BooleanLiteral(if (not) !value else value)
            is String -> SqlExpr.UnsafeRaw(value)
            else -> SqlExpr.StringLiteral(value.toString())
        }
    }

    fun isNullConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? {
        val expr = left ?: field?.let { column(it, tableName) } ?: return null
        return SqlExpr.Binary(expr, SqlBinaryOperator.Is(withNot = not), SqlExpr.NullLiteral)
    }

    fun equalConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        comparisonConditionExpr(
            field,
            left,
            not,
            value,
            tableName,
            noValueStrategyType,
            positiveOperator = SqlBinaryOperator.Equal,
            negativeOperator = SqlBinaryOperator.NotEqual,
            quantifiedOperator = SqlQuantifiedComparisonOperator.Equal
        ) { NoValueStrategyType.JudgeNull }

    fun greaterThanConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        comparisonConditionExpr(
            field,
            left,
            not,
            value,
            tableName,
            noValueStrategyType,
            positiveOperator = SqlBinaryOperator.GreaterThan,
            negativeOperator = SqlBinaryOperator.LessThanEqual,
            quantifiedOperator = SqlQuantifiedComparisonOperator.GreaterThan
        ) { NoValueStrategyType.False }

    fun greaterThanOrEqualConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        comparisonConditionExpr(
            field,
            left,
            not,
            value,
            tableName,
            noValueStrategyType,
            positiveOperator = SqlBinaryOperator.GreaterThanEqual,
            negativeOperator = SqlBinaryOperator.LessThan,
            quantifiedOperator = SqlQuantifiedComparisonOperator.GreaterThanEqual
        ) { NoValueStrategyType.False }

    fun lessThanConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        comparisonConditionExpr(
            field,
            left,
            not,
            value,
            tableName,
            noValueStrategyType,
            positiveOperator = SqlBinaryOperator.LessThan,
            negativeOperator = SqlBinaryOperator.GreaterThanEqual,
            quantifiedOperator = SqlQuantifiedComparisonOperator.LessThan
        ) { NoValueStrategyType.False }

    fun lessThanOrEqualConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        comparisonConditionExpr(
            field,
            left,
            not,
            value,
            tableName,
            noValueStrategyType,
            positiveOperator = SqlBinaryOperator.LessThanEqual,
            negativeOperator = SqlBinaryOperator.GreaterThan,
            quantifiedOperator = SqlQuantifiedComparisonOperator.LessThanEqual
        ) { NoValueStrategyType.False }

    fun likeConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? {
        val leftExpr = left ?: field?.let { column(it, tableName) } ?: return null
        val noValueStrategy = noValueStrategy(
            value,
            emptyCollectionIsNoValue = false,
            explicit = noValueStrategyType,
            updateDeleteStrategy = { trueWhenNegatedFalseWhenPositive(not) }
        )
        if (noValueStrategy != null) {
            return when (noValueStrategy) {
                NoValueStrategyType.Ignore -> null
                NoValueStrategyType.False -> SqlExpr.BooleanLiteral(false)
                NoValueStrategyType.True -> SqlExpr.BooleanLiteral(true)
                NoValueStrategyType.JudgeNull -> SqlExpr.Binary(leftExpr, SqlBinaryOperator.Is(withNot = not), SqlExpr.NullLiteral)
                NoValueStrategyType.Auto -> null
            }
        }
        val baseField = field ?: Field("value", "value")
        val rightExpr = value.toLikeConditionValueExpr(baseField)
        return SqlExpr.Like(leftExpr, rightExpr, withNot = not)
    }

    fun startsWithConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        literalLikeConditionExpr(field, left, not, value, tableName, noValueStrategyType, prefixWildcard = false, suffixWildcard = true)

    fun endsWithConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        literalLikeConditionExpr(field, left, not, value, tableName, noValueStrategyType, prefixWildcard = true, suffixWildcard = false)

    fun containsConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? =
        literalLikeConditionExpr(field, left, not, value, tableName, noValueStrategyType, prefixWildcard = true, suffixWildcard = true)

    private fun literalLikeConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String?,
        noValueStrategyType: NoValueStrategyType?,
        prefixWildcard: Boolean,
        suffixWildcard: Boolean
    ): SqlExpr? {
        val leftExpr = left ?: field?.let { column(it, tableName) } ?: return null
        val noValueStrategy = noValueStrategy(
            value,
            emptyCollectionIsNoValue = false,
            explicit = noValueStrategyType,
            updateDeleteStrategy = { trueWhenNegatedFalseWhenPositive(not) }
        )
        if (noValueStrategy != null) {
            return when (noValueStrategy) {
                NoValueStrategyType.Ignore -> null
                NoValueStrategyType.False -> SqlExpr.BooleanLiteral(false)
                NoValueStrategyType.True -> SqlExpr.BooleanLiteral(true)
                NoValueStrategyType.JudgeNull -> SqlExpr.Binary(leftExpr, SqlBinaryOperator.Is(withNot = not), SqlExpr.NullLiteral)
                NoValueStrategyType.Auto -> null
            }
        }
        val baseField = field ?: Field("value", "value")
        val rightExpr = value.toLiteralLikeConditionValueExpr(baseField, prefixWildcard, suffixWildcard)
        return SqlExpr.Like(
            leftExpr,
            rightExpr,
            escape = SqlExpr.StringLiteral(DEFAULT_LIKE_ESCAPE.toString()),
            withNot = not
        )
    }

    fun regexpConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? {
        val leftExpr = left ?: field?.let { column(it, tableName) } ?: return null
        val noValueStrategy = noValueStrategy(
            value,
            emptyCollectionIsNoValue = false,
            explicit = noValueStrategyType,
            updateDeleteStrategy = { trueWhenNegatedFalseWhenPositive(not) }
        )
        if (noValueStrategy != null) return noValueSqlExpr(leftExpr, noValueStrategy, not)
        val baseField = field ?: Field("value", "value")
        val rightExpr = value.toConditionValueExpr(baseField, baseField.parameterBaseName("Pattern"))
        return SqlExpr.Binary(leftExpr, if (not) SqlBinaryOperator.NotRegexp else SqlBinaryOperator.Regexp, rightExpr)
    }

    fun inConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? {
        val leftExpr = left ?: field?.let { column(it, tableName) } ?: return null
        val noValueStrategy = noValueStrategy(
            value,
            emptyCollectionIsNoValue = true,
            explicit = noValueStrategyType,
            updateDeleteStrategy = { trueWhenNegatedFalseWhenPositive(not) },
            queryStrategy = {
                if (value.isEmptyArrayOrCollection()) trueWhenNegatedFalseWhenPositive(not) else NoValueStrategyType.Ignore
            }
        )
        if (noValueStrategy != null) return noValueSqlExpr(leftExpr, noValueStrategy, not)
        val baseField = field ?: Field("value", "value")
        return SqlExpr.In(leftExpr, value.toInRightOperand(baseField), withNot = not)
    }

    fun betweenConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String? = field?.tableName,
        noValueStrategyType: NoValueStrategyType? = null
    ): SqlExpr? {
        val leftExpr = left ?: field?.let { column(it, tableName) } ?: return null
        val noValueStrategy = noValueStrategy(
            value,
            emptyCollectionIsNoValue = false,
            explicit = noValueStrategyType,
            updateDeleteStrategy = { trueWhenNegatedFalseWhenPositive(not) }
        )
        if (noValueStrategy != null) return noValueSqlExpr(leftExpr, noValueStrategy, not)
        return value.toBetweenExpr(leftExpr, not)
    }

    private fun comparisonConditionExpr(
        field: Field?,
        left: SqlExpr?,
        not: Boolean,
        value: Any?,
        tableName: String?,
        noValueStrategyType: NoValueStrategyType?,
        positiveOperator: SqlBinaryOperator,
        negativeOperator: SqlBinaryOperator,
        quantifiedOperator: SqlQuantifiedComparisonOperator,
        updateDeleteNoValueStrategy: () -> NoValueStrategyType
    ): SqlExpr? {
        val leftExpr = left ?: field?.let { column(it, tableName) } ?: return null
        val noValueStrategy = noValueStrategy(
            value,
            emptyCollectionIsNoValue = false,
            explicit = noValueStrategyType,
            updateDeleteStrategy = updateDeleteNoValueStrategy
        )
        if (noValueStrategy != null) return noValueSqlExpr(leftExpr, noValueStrategy, not)
        if (value is QuantifiedSubqueryValue) {
            return quantifiedComparisonExpr(leftExpr, quantifiedOperator, value)
        }
        val baseField = field ?: Field("value", "value")
        val rightExpr = value.toConditionValueExpr(baseField, baseField.comparisonParameterBaseName(positiveOperator))
        return SqlExpr.Binary(leftExpr, if (not) negativeOperator else positiveOperator, rightExpr)
    }

    private fun noValueStrategy(
        value: Any?,
        emptyCollectionIsNoValue: Boolean,
        explicit: NoValueStrategyType?,
        updateDeleteStrategy: () -> NoValueStrategyType,
        queryStrategy: () -> NoValueStrategyType = { NoValueStrategyType.Ignore }
    ): NoValueStrategyType? {
        val noValue = value == null || (emptyCollectionIsNoValue && value.isEmptyArrayOrCollection())
        if (!noValue) return null
        if (explicit != null && explicit != NoValueStrategyType.Auto) return explicit
        return when (operationType) {
            KOperationType.UPDATE, KOperationType.DELETE -> updateDeleteStrategy()
            else -> queryStrategy()
        }
    }

    private fun trueWhenNegatedFalseWhenPositive(not: Boolean): NoValueStrategyType =
        if (not) NoValueStrategyType.True else NoValueStrategyType.False

    private fun noValueSqlExpr(leftExpr: SqlExpr, strategy: NoValueStrategyType, not: Boolean): SqlExpr? =
        when (strategy) {
            NoValueStrategyType.Ignore -> null
            NoValueStrategyType.False -> SqlExpr.BooleanLiteral(false)
            NoValueStrategyType.True -> SqlExpr.BooleanLiteral(true)
            NoValueStrategyType.JudgeNull -> SqlExpr.Binary(leftExpr, SqlBinaryOperator.Is(withNot = not), SqlExpr.NullLiteral)
            NoValueStrategyType.Auto -> null
        }

    /**
     * Capture the subquery and its parameters at the original predicate evaluation point.
     * Plain SELECT planning needs no connector. Do not resolve a tenant route before the
     * caller supplies the actual wrapper to build or execute the enclosing statement.
     */
    internal fun materializePredicateQuery(query: KSelectable<*>): SqlQuery {
        val independent = query is SelectClause<*, *, *> && query.canPlanWithoutConnector()
        return query.materializeSqlQuery(
            parameterValues,
            wrapper = if (independent) NoneDataSourceWrapper else null,
            parameterFields = parameterFields,
            slotBindings = compiledSqlSlots
        )
    }

    /**
     * Only the final built-in SelectClause has this planning contract. Soft-delete values
     * depend on the dialect and SQL Server may need a synthetic ORDER BY for OFFSET.
     * A nested source, projection or ordering can call a custom planner, so preserve the
     * original route when we cannot establish independence from the current clause alone.
     */
    private fun SelectClause<*, *, *>.canPlanWithoutConnector(): Boolean {
        if (context.logicDeleteStrategy != null || context.sourceQuery != null) return false
        if (context.limit?.offset != null && context.orderByItems.isEmpty()) return false
        if (context.orderByItems.any { it is SelectOrderItem.SelectableItem }) return false
        // Physical captures contain only materialized columns and expressions.
        return context.physicalSelection != null ||
            context.projectionItems.none { it is KTableForSelect.ProjectionItem.ScalarSubqueryValue }
    }

    private fun Any?.toConditionValueExpr(field: Field, parameterBaseName: String = field.parameterBaseName()): SqlExpr =
        when (this) {
            is SqlExpr -> this
            is KronosFunctionExpr -> expr
            is Field -> column(this)
            is KSelectable<*> -> SqlExpr.Subquery(
                materializePredicateQuery(this)
            )
            is QuantifiedSubqueryValue -> SqlExpr.Subquery(
                materializePredicateQuery(query)
            )
            null -> SqlExpr.NullLiteral
            else -> bindParameter(field, this, parameterBaseName)
        }

    private fun Any?.toLikeConditionValueExpr(field: Field): SqlExpr =
        when (this) {
            is SqlExpr -> this
            is KronosFunctionExpr -> expr
            is Field -> column(this)
            is KSelectable<*> -> SqlExpr.Subquery(
                materializePredicateQuery(this)
            )
            is QuantifiedSubqueryValue -> SqlExpr.Subquery(
                materializePredicateQuery(query)
            )
            null -> SqlExpr.NullLiteral
            else -> bindParameter(
                field,
                PreparedValue(
                    value = toString(),
                    sourceType = typeOf<String>(),
                    kind = PreparedValueKind.READY_DATABASE_VALUE
                ),
                field.parameterBaseName()
            )
        }

    private fun Any?.toLiteralLikeConditionValueExpr(
        field: Field,
        prefixWildcard: Boolean,
        suffixWildcard: Boolean
    ): SqlExpr =
        when (this) {
            is SqlExpr -> this
            is KronosFunctionExpr -> expr
            is Field -> column(this)
            is KSelectable<*> -> SqlExpr.Subquery(
                materializePredicateQuery(this)
            )
            is QuantifiedSubqueryValue -> SqlExpr.Subquery(
                materializePredicateQuery(query)
            )
            null -> SqlExpr.NullLiteral
            else -> bindParameter(
                field,
                PreparedValue(
                    value = toLiteralLikePattern(prefixWildcard, suffixWildcard),
                    sourceType = typeOf<String>(),
                    kind = PreparedValueKind.READY_DATABASE_VALUE
                ),
                field.parameterBaseName()
            )
        }

    private fun Any.toLiteralLikePattern(prefixWildcard: Boolean, suffixWildcard: Boolean): String =
        buildString {
            if (prefixWildcard) append('%')
            append(escapeLikeLiteral(this@toLiteralLikePattern.toString()))
            if (suffixWildcard) append('%')
        }

    private fun Any?.toInRightOperand(field: Field): SqlInRightOperand =
        when (this) {
            is KSelectable<*> -> SqlInRightOperand.Subquery(
                materializePredicateQuery(this)
            )
            is Iterable<*> -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is Array<*> -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is BooleanArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is ByteArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is CharArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is DoubleArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is FloatArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is IntArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is LongArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            is ShortArray -> SqlInRightOperand.Values(listOf(bindListParameter(field, this)))
            else -> SqlInRightOperand.Values(listOf(toConditionValueExpr(field)))
        }

    private fun bindListParameter(field: Field, values: Any?): SqlExpr =
        bindParameter(field, values, field.listParameterBaseName(), expandAsList = true)

    private fun Any?.toBetweenExpr(leftExpr: SqlExpr, not: Boolean): SqlExpr? {
        val range = this as? ClosedRange<*> ?: return null
        return SqlExpr.Between(leftExpr, range.start.toLiteralExpr(), range.endInclusive.toLiteralExpr(), withNot = not)
    }

    private fun Any?.toLiteralExpr(): SqlExpr =
        when (this) {
            is SqlExpr -> this
            is KronosFunctionExpr -> expr
            is Field -> column(this)
            null -> SqlExpr.NullLiteral
            is String -> SqlExpr.StringLiteral(this)
            is Boolean -> SqlExpr.BooleanLiteral(this)
            is Number -> SqlExpr.NumberLiteral(toString())
            is Char -> SqlExpr.StringLiteral(toString())
            else -> SqlExpr.StringLiteral(toString())
        }

    fun quantifiedComparisonExpr(
        left: SqlExpr,
        operator: SqlQuantifiedComparisonOperator,
        value: QuantifiedSubqueryValue
    ): SqlExpr =
        SqlExpr.QuantifiedComparisonPredicate(
            expr = left,
            operator = operator,
            quantifier = value.quantifier,
            query = materializePredicateQuery(value.query)
        )

    fun existsExpr(query: KSelectable<*>, not: Boolean): SqlExpr =
        SqlExpr.ExistsPredicate(
            materializePredicateQuery(query),
            withNot = not
        )

    fun tupleExpr(fields: List<Field>): SqlExpr =
        SqlExpr.Tuple(fields.map { column(it) })

    /**
     * The first predicate on a field can use its name directly. Allocate counters
     * only for repeated fields and skip suffixes reserved by nested queries.
     */
    private fun allocateParameterName(baseName: String): String {
        if (!parameterValues.containsKey(baseName)) {
            return baseName
        }
        val counters = parameterNameCounter ?: mutableMapOf<String, Int>().also { parameterNameCounter = it }
        var count = counters[baseName] ?: 0
        var candidate: String
        do {
            count++
            candidate = "$baseName@$count"
        } while (parameterValues.containsKey(candidate))
        counters[baseName] = count
        return candidate
    }

    operator fun Any?.plus(@Suppress("UNUSED_PARAMETER") other: Any?): Any? = null

    operator fun Any?.minus(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    operator fun Any?.times(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    operator fun Any?.div(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    operator fun Any?.rem(@Suppress("UNUSED_PARAMETER") other: Any?): Number? = null

    /**
     * Retrieves the source value based on the provided 'fieldName'.
     *
     * @param fieldName the name of the field to retrieve the value for
     * @return the value associated with the provided 'fieldName', or null if not found
     */
    fun sourceValueByFieldName(fieldName: String): Any? {
        return sourceValues[fieldName]
    }

    val <T : Any?> T?.value get() = this

    @get:JvmName("valueN")
    val <T: Any> T.value get() = this

    /**
     * Check if the iterable contains the element
     *
     * Only for compiler plugin condition rewriting
     *
     * This expression always return `true` whether the iterable contains the element or not
     *
     * @param other the element to check
     * @return `true`
     */

    operator fun <K> Iterable<K?>?.contains(other: @kotlin.internal.NoInfer K?) = true

    @JvmName("containsOutK")
    operator fun <K> Collection<K?>?.contains(other: @kotlin.internal.NoInfer K?) = true

    operator fun <K> Array<K?>?.contains(other: @kotlin.internal.NoInfer K?) = true

    @JvmName("containsOutK")
    operator fun <K> Array<out K?>?.contains(other: @kotlin.internal.NoInfer K?) = true

    operator fun IntArray?.contains(other: @kotlin.internal.NoInfer Number?) = true

    operator fun LongArray?.contains(other: @kotlin.internal.NoInfer Number?) = true

    operator fun FloatArray?.contains(other: @kotlin.internal.NoInfer Number?) = true

    operator fun DoubleArray?.contains(other: @kotlin.internal.NoInfer Number?) = true

    operator fun CharArray?.contains(other: @kotlin.internal.NoInfer Char?) = true

    operator fun BooleanArray?.contains(other: @kotlin.internal.NoInfer Boolean?) = true

    operator fun CharSequence?.contains(other: @kotlin.internal.NoInfer Char?) = true
    
    operator fun CharSequence?.contains(other: CharSequence): Boolean = true

    @JvmName("containsSelectable")
    operator fun KSelectable<*>?.contains(@Suppress("UNUSED_PARAMETER") other: Any?) = true

    fun exists(@Suppress("UNUSED_PARAMETER") query: KSelectable<*>): Boolean = true

    @Suppress("UNCHECKED_CAST")
    fun <T> any(query: KSelectable<*>): T? =
        QuantifiedSubqueryValue(query, SqlSubqueryQuantifier.Any) as T?

    @Suppress("UNCHECKED_CAST")
    fun <T> some(query: KSelectable<*>): T? =
        QuantifiedSubqueryValue(query, SqlSubqueryQuantifier.Some) as T?

    @Suppress("UNCHECKED_CAST")
    fun <T> all(query: KSelectable<*>): T? =
        QuantifiedSubqueryValue(query, SqlSubqueryQuantifier.All) as T?

    val CharSequence?.contains get() = true

    fun <T> T?.cast() = this as Any?

    operator fun KPojo.minus(field: Any?) = this

    /**
     * Check if the Comparable<*> is greater than the specified
     *
     * Only for compiler plugin condition rewriting
     *
     * Return 1 whether which one is greater
     *
     * @param other The Comparable<*> to compare with.
     * @param T The type of the Comparable<*> to compare with.
     * @return `1`
     */
    operator fun <T> Comparable<T>?.compareTo(other: Comparable<T>?) = 1

    /**
     * Check if the Comparable<*> is greater than the specified
     *
     * Only for compiler plugin condition rewriting
     *
     * Return 1 whether which one is greater
     *
     * @param other The Comparable<*> to compare with.
     * @param T The type of the Comparable<*> to compare with.
     * @param R The type of the Comparable<*> to compare with.
     * @return `1`
     */
    @JvmName("compareToDifferentType")
    @UnsafeCondition("It's not safe to compare different Type, use `.cast()` to declare that the expression is safe.")
    operator fun <T, R> Comparable<T>?.compareTo(other: Comparable<R>?) = 1

    /**
     * Check if the Comparable<*> is greater than the specified
     *
     * Only for compiler plugin condition rewriting
     *
     * Return 1 whether which one is greater
     *
     * @param other The Comparable<*> to compare with.
     * @return `1`
     */
    operator fun Any?.compareTo(other: Any?) = 1

    /**
     * Keeps this SQL predicate when [boolean] is true.
     *
     * This is a Kronos condition-DSL operator rather than Kotlin's standard [kotlin.takeIf]. The nullable
     * receiver represents the SQL predicate produced by the expression on the left. [boolean] is evaluated
     * as ordinary Kotlin code and does not become part of the generated SQL.
     *
     * Example `User().filter { (it.age >= minAge).takeIf(enabled) }`
     *
     * @param boolean whether this SQL predicate should be kept
     * @return a compiler-rewritten placeholder value
     */
    fun Boolean?.takeIf(boolean: Boolean) = true

    /**
     * Keeps this SQL predicate when [boolean] is false.
     *
     * This is a Kronos condition-DSL operator rather than Kotlin's standard [kotlin.takeUnless]. The nullable
     * receiver represents the SQL predicate produced by the expression on the left. [boolean] is evaluated
     * as ordinary Kotlin code and does not become part of the generated SQL.
     *
     * Example: `where { (it.status == 0).takeUnless(includeInactive) }`
     *
     * @param boolean whether this SQL predicate should be omitted
     * @return a compiler-rewritten placeholder value
     */
    fun Boolean?.takeUnless(boolean: Boolean) = true

    /**
     * Checks if the given value is like the specified string.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is like the string or not
     *
     * @param other The string to compare with.
     * @return `true`
     */
    infix fun Comparable<*>?.like(other: String?) = true

    /**
     * Checks if the given value is not like the specified string.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is not like the string or not
     *
     * @param other The string to compare with.
     * @return `true`
     */
    infix fun Comparable<*>?.notLike(other: String?) = true

    /**
     * Checks if the given value is between the specified range.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is between the range or not
     *
     * @param other The range to compare with.
     * @return `true`
     */
    infix fun Comparable<*>?.between(other: ClosedRange<*>?) = true

    /**
     * Checks if the given value is not between the specified range.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is not between the range or not
     *
     * @param other The range to compare with.
     * @return `true`
     */
    infix fun Comparable<*>?.notBetween(other: ClosedRange<*>?) = true

    /**
     * Checks if the given value matches the specified string.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value matches the string or not
     *
     * @param other The string to compare with.
     * @return `true`
     */
    infix fun Comparable<*>?.startsWith(other: String?) = true

    /**
     * Checks if the given value matches the specified string.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value matches the string or not
     *
     * @param other The string to compare with.
     * @return `true`
     */
    infix fun Comparable<*>?.endsWith(other: String?) = true

    infix fun Comparable<*>?.regexp(other: String?) = true

    infix fun Comparable<*>?.notRegexp(other: String?) = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    fun String?.asSql() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    fun Boolean?.asSql() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.eq get() = true

    val KPojo.eq get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.neq get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.like get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.notLike get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.startsWith get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.endsWith get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Any?.isNull get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Any?.notNull get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.lt get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.gt get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.le get() = true

    /**
     * Checks if the given value is null.
     *
     * Only for compiler plugin condition rewriting
     *
     * Return `true` whether the value is null or not
     *
     * @return `true`
     */
    val Comparable<*>?.ge get() = true

    val Comparable<*>?.regexp get() = true

    val Comparable<*>?.notRegexp get() = true

    fun buildContainsStr(str: String?): String? {
        return if(str == null) null
        else "%$str%"
    }

    companion object {
        /**
         * Runs the given block on a new instance of [KTableForCondition] with the given [T] object as the data source.
         *
         * @param T The type of the KPojo object.
         * @param block The block of code to be applied to the [KTableForCondition] instance.
         */
        fun <T : KPojo> T.afterFilter(block: KTableForCondition<T>.(T) -> Unit) {
            KTableForCondition<T>().block(this)
        }

        fun <T : KPojo> T.afterFilter(
            sourceBinding: SourceBinding?,
            block: KTableForCondition<T>.(T) -> Unit
        ) {
            KTableForCondition<T>(sourceBinding).block(this)
        }
    }
}

data class QuantifiedSubqueryValue(
    val query: KSelectable<*>,
    val quantifier: SqlSubqueryQuantifier
)

/**
 * Both general callbacks and direct SELECT calls own a private slot scope while resolving a
 * comparison. Keep SQL construction and distinct slot allocation identical in both paths.
 * A successful cache lookup shares only syntax. The live descriptor, value and conversion
 * policy belong to this execution, even when two reads share an operand in a pair.
 */
internal fun SqlSlotBindings.bindScalarComparison(
    source: SourceBinding?,
    callSiteId: String,
    shapeCode: Long,
    operator: SqlBinaryOperator,
    field: Field,
    value: Any?,
    sourceType: KType?,
    sourceTypeInfo: StaticTypeInfo?,
    functionName: String? = null,
    paired: Boolean = false,
    candidate: SqlExpr? = null
): SqlExpr.Binary {
    val sourceField = source?.bindField(field) ?: field
    val tableName = source.comparisonQualifier(field, sourceField, functionName)
    val columnName = source?.columnName(sourceField) ?: sourceField.columnName
    val predicate = if (paired && value != null && functionName == null) {
        pairOperand(candidate, callSiteId, operator, tableName, columnName)
    } else {
        CompiledSqlAstCache.scalarComparison(
            callSiteId, shapeCode, tableName, columnName, operator, value == null, functionName
        )
    }
    // IS NULL / IS NOT NULL have no runtime argument. For every other shape,
    // claim the cached placeholder after the preceding conditions in this scope.
    val parameter = predicate.right as? SqlExpr.Parameter ?: return predicate
    // A function's result type may differ from its input, e.g. length(name) > 5.
    val target = if (functionName == null) sourceField else Field(functionName, functionName)
    return bindOperand(predicate, parameter, value, target, sourceType, sourceTypeInfo)
}

/** Only function arguments can omit their source qualifier under the current function policy. */
private fun SourceBinding?.comparisonQualifier(field: Field, bound: Field, functionName: String?): String? =
    if (functionName != null && !KronosFunctionExpressions.fieldArgumentsAreQualified()) null
    else comparisonTableName(field, bound)

/** A routed or renamed column must replace only its own operand in a cached pair. */
private fun pairOperand(
    candidate: SqlExpr?, site: String, operator: SqlBinaryOperator, table: String?, column: String
): SqlExpr.Binary =
    if (candidate is SqlExpr.Binary && candidate.matchesColumnSlot(site, operator, table, column)) candidate
    else CompiledSqlAstCache.newPairOperand(site, operator, table, column)

/** Reuse the routed descriptor unless a custom field requires its original getter sequence. */
internal fun SourceBinding?.comparisonTableName(field: Field, bound: Field): String? = when {
    this == null -> bound.tableName.takeIf { it.isNotBlank() }
    dynamicTableNames.isNotEmpty() && field::class != Field::class -> columnTableName(field)
    else -> (alias ?: bound.tableName.ifBlank { tableName ?: field.tableName }).takeIf { it.isNotBlank() }
}

/** Repeated call sites move only their local placeholder, leaving the original comparison intact. */
internal fun SqlSlotBindings.bindOperand(
    predicate: SqlExpr.Binary, parameter: SqlExpr.Parameter, value: Any?, field: Field,
    sourceType: KType?, sourceTypeInfo: StaticTypeInfo? = null
): SqlExpr.Binary {
    val original = parameter.parameter as SqlParameter.SlotRef
    val slot = bindOperandValue(original, value, field, sourceType, sourceTypeInfo)
    return if (slot === original) predicate else predicate.copy(right = SqlExpr.Parameter(slot))
}

/** A pair hit retains only direct columns and first-use slots. Check both names before reuse. */
private fun SqlExpr.Binary.matchesColumnSlot(
    site: String, op: SqlBinaryOperator, table: String?, name: String
): Boolean {
    if (operator !== op) return false
    val column = left as SqlExpr.Column
    if (column.columnName != name || column.tableName != table) return false
    val slot = (right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
    return slot.callSiteId == site
}

private fun Field.parameterBaseName(suffix: String = ""): String {
    val base = name.ifBlank { columnName }
    return if (suffix.isEmpty()) base else base + suffix
}

/** Retain a compiled key only if the current metadata still produces the same public name. */
internal fun Field.listParameterBaseName(compiled: String? = null): String {
    val base = parameterBaseName()
    val suffix = "List"
    if (compiled != null && compiled.length == base.length + suffix.length &&
        compiled.startsWith(base) && compiled.endsWith(suffix)
    ) return compiled
    return base + suffix
}

/**
 * Check the width of a membership source without consuming its iterator. Callers with
 * a plain Iterable must first snapshot it once, before applying a no-value strategy.
 */
internal fun Any?.isEmptyArrayOrCollection(): Boolean = when (this) {
    is Collection<*> -> isEmpty()
    is Array<*> -> isEmpty()
    is BooleanArray -> isEmpty()
    is CharArray -> isEmpty()
    else -> isEmptyNumericArray()
}

/** Primitive arrays do not implement Array<*> and checking their size needs no boxing. */
private fun Any?.isEmptyNumericArray(): Boolean = when (this) {
    is ByteArray -> isEmpty()
    is ShortArray -> isEmpty()
    is IntArray -> isEmpty()
    is LongArray -> isEmpty()
    is FloatArray -> isEmpty()
    is DoubleArray -> isEmpty()
    else -> false
}

/** Keep direct and callback comparisons on the same public parameter spelling. */
internal fun Field.comparisonParameterBaseName(operator: SqlBinaryOperator): String =
    when (operator) {
        SqlBinaryOperator.GreaterThan,
        SqlBinaryOperator.GreaterThanEqual -> parameterBaseName("Min")
        SqlBinaryOperator.LessThan,
        SqlBinaryOperator.LessThanEqual -> parameterBaseName("Max")
        else -> parameterBaseName()
    }
