/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.dsl.QuantifiedSubqueryValue
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.dsl.isEmptyArrayOrCollection
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlQuantifiedComparisonOperator
import com.kotlinorm.syntax.expr.SqlUnaryOperator
import com.kotlinorm.syntax.inspect.SqlNodeWalker
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable

/**
 * FIR emits the SQL operator after propagating negation to both children. Each child
 * registers its own bindings. An omitted branch contributes nothing, even inside OR.
 */
fun compiledLogicalPredicate(
    site: String, operator: SqlBinaryOperator, left: SqlExpr?, right: SqlExpr?
): SqlExpr? {
    require(operator === SqlBinaryOperator.And || operator === SqlBinaryOperator.Or)
    if (left == null) return right
    if (right == null) return left
    return CompiledSqlAstCache.logicalPredicate(site, operator, left, right, SqlExpr::isReusablePredicate)
}

/** Bind an ordinary non-null scalar while retaining the clause's publicly observable parameter name. */
fun compiledFieldComparison(
    scope: KTableForCondition<*>, site: String, operator: SqlBinaryOperator, field: Field, value: Any
): SqlExpr {
    require(operator !is SqlBinaryOperator.UnsafeCustom)
    val name = scope.recordComparisonParameter(field, value, operator)
    return scope.sourceBinding.fieldPredicate(site, field, name, operator, false)
}

/**
 * A collection membership has one parameter regardless of width. Snapshot single-pass
 * inputs once, and delegate absent or empty values to the scope's read/write policy.
 * Other contains overloads may resolve to a subquery or a custom operand.
 */
fun compiledFieldMembership(
    scope: KTableForCondition<*>, site: String, field: Field, input: Any?, negated: Boolean
): SqlExpr? {
    if (input == null) return scope.inConditionExpr(field, null, negated, null)
    if (!input.isListInput()) return compiledCachedPredicate(scope, site, "IN", field, input, negated)
    return scope.fieldMembership(site, field, input.membershipValues(), negated)
}

/** Only a nonempty collection has a SQL placeholder to cache and a JDBC value to bind. */
private fun KTableForCondition<*>.fieldMembership(
    site: String, field: Field, values: Any, negated: Boolean
): SqlExpr? {
    if (values.isEmptyArrayOrCollection()) return inConditionExpr(field, null, negated, values)
    val name = recordListParameter(field, values)
    return sourceBinding.fieldPredicate(site, field, name, null, negated)
}

/** Resolve identifiers against the actual source, including JOIN aliases and derived columns. */
internal fun SourceBinding?.fieldPredicate(
    site: String, field: Field, name: String, operator: SqlBinaryOperator?, negated: Boolean
): SqlExpr {
    val table = if (this != null) columnTableName(field) else field.tableName.takeIf { it.isNotBlank() }
    // columnTableName already resolves table routing. bindField changes only the
    // table, so deriving a column label does not require a second Field copy.
    val column = this?.columnName(field) ?: field.columnName
    return CompiledSqlAstCache.fieldPredicate(site, table, column, name, operator, negated)
}

/** Dynamic operands retain their full scope, including subquery imports and missing-value strategies. */
fun compiledCachedPredicate(
    scope: KTableForCondition<*>,
    site: String,
    kind: String,
    lhs: Any?,
    rhs: Any?,
    negated: Boolean
): SqlExpr? {
    if (kind == "IN" && rhs != null && rhs.isListInput()) {
        return scope.membership(site, lhs, rhs, negated)
    }

    // Preserve existing parameter names for literal comparisons and reusable callbacks.
    // Resolve the placeholder before cache lookup, never put a captured value in the key.
    val left = scope.predicateOperand(lhs, site, LEFT_COLUMN)
    if (left != null) {
        if (kind != "NULL" && kind != "NOT_NULL" && (rhs is KSelectable<*> || rhs is QuantifiedSubqueryValue)) {
            return scope.queryPredicate(site, kind, left, rhs, negated)
        }
        val right = when (kind) {
            "NULL", "NOT_NULL" -> SqlExpr.NullLiteral
            "IN" -> null
            else -> scope.predicateOperand(rhs, site, RIGHT_COLUMN)
                ?: if (rhs != null && rhs !is SqlExpr && lhs is Field) {
                    val name = scope.recordComparisonParameter(lhs, rhs, kind)
                    CompiledSqlAstCache.getOrBuild(site, "predicate:parameter:$name") {
                        SqlExpr.Parameter(SqlParameter.Named(name))
                    }
                } else null
        }
        if (right != null) return binaryPredicate(site, kind, left, right, negated)
    }
    return if (negated) compiledNegativePredicate(scope, kind, lhs, rhs) else compiledPredicate(scope, kind, lhs, rhs)
}

private const val LEFT_COLUMN = 0x30001L
private const val RIGHT_COLUMN = 0x30002L

/** Resolve field ownership exactly as KTableForCondition.column does, without building a candidate column. */
private fun KTableForCondition<*>.predicateOperand(value: Any?, site: String, code: Long): SqlExpr? =
    when (value) {
        is Field -> {
            val binding = sourceBinding
            val table = if (binding != null) binding.columnTableName(value) else value.tableName.takeIf { it.isNotBlank() }
            val column = binding?.columnName(value) ?: value.columnName
            CompiledSqlAstCache.column(site, code, table, column)
        }
        is KronosFunctionExpr -> value.expr
        else -> null
    }

/** A one-shot Iterable cannot be probed for emptiness and then traversed again by JDBC. */
internal fun Any.membershipValues(): Any = if (this is Iterable<*> && this !is Collection<*>) toList() else this

/** The SQL has a single expanding parameter irrespective of cardinality or primitive array type. */
internal fun Any.isListInput(): Boolean =
    this is Iterable<*> || this is Array<*> || this is BooleanArray || this is ByteArray ||
        this is CharArray || this is ShortArray || this is IntArray || this is LongArray ||
        this is FloatArray || this is DoubleArray

/**
 * Only non-empty inputs use the expanding AST. One-shot iterables are materialized before
 * the emptiness check so that it cannot consume data meant for the JDBC driver.
 */
private fun KTableForCondition<*>.membership(
    site: String, lhs: Any?, rhs: Any, negated: Boolean
): SqlExpr? {
    val values = rhs.membershipValues()
    if (lhs is Field) return fieldMembership(site, lhs, values, negated)
    val function = lhs as? KronosFunctionExpr ?: return null
    val field = Field(function.functionName, function.functionName)
    if (values.isEmptyArrayOrCollection()) return inConditionExpr(field, function.expr, negated, values)
    val name = recordListParameter(field, values)
    return reusePredicate(site, "in:$negated:$name", listOf(function.expr)) {
        val parameter = SqlExpr.Parameter(SqlParameter.Named(name), expandAsList = true)
        SqlExpr.In(function.expr, SqlInRightOperand.Values(listOf(parameter)), withNot = negated)
    }
}

/** Normalize negated inequalities only after checking the input's missing-value policy. */
private fun binaryPredicate(site: String, kind: String, left: SqlExpr, right: SqlExpr, negated: Boolean): SqlExpr {
    val operator = when (kind) {
        "NULL", "NOT_NULL" -> SqlBinaryOperator.Is(withNot = kind == "NOT_NULL")
        "NULL_SAFE_EQ", "NULL_SAFE_NE" -> SqlBinaryOperator.IsDistinctFrom(withNot = kind == "NULL_SAFE_EQ")
        "EQ" -> SqlBinaryOperator.Equal
        "NOT_EQ" -> SqlBinaryOperator.NotEqual
        "LT" -> if (negated) SqlBinaryOperator.GreaterThanEqual else SqlBinaryOperator.LessThan
        "LT_EQ" -> if (negated) SqlBinaryOperator.GreaterThan else SqlBinaryOperator.LessThanEqual
        "GT" -> if (negated) SqlBinaryOperator.LessThanEqual else SqlBinaryOperator.GreaterThan
        "GT_EQ" -> if (negated) SqlBinaryOperator.LessThan else SqlBinaryOperator.GreaterThanEqual
        else -> error("Unsupported predicate $kind")
    }
    return reusePredicate(site, "$kind:$negated", listOf(left, right)) { SqlExpr.Binary(left, operator, right) }
}

/**
 * Materialize once per execution to import child bindings, even on a cache hit. The final child
 * query, after parameter renaming, participates in structural equality. Negating ANY requires
 * ALL with the inverse comparison, so negate the complete quantified predicate instead.
 */
private fun KTableForCondition<*>.queryPredicate(
    site: String, kind: String, left: SqlExpr, value: Any, negated: Boolean
): SqlExpr {
    val quantified = value as? QuantifiedSubqueryValue
    val query = materializePredicateQuery(quantified?.query ?: value as KSelectable<*>)
    val right = SqlExpr.Subquery(query)
    if (kind == "IN") {
        return reusePredicate(site, "membership:$negated", listOf(left, right)) {
            SqlExpr.In(left, SqlInRightOperand.Subquery(query), withNot = negated)
        }
    }
    if (quantified == null) return binaryPredicate(site, kind, left, right, negated)
    val quantifier = quantified.quantifier
    return reusePredicate(site, "quantified:$kind:$negated:$quantifier", listOf(left, right)) {
        val predicate = SqlExpr.QuantifiedComparisonPredicate(left, quantifiedOperator(kind), quantifier, query)
        if (negated) SqlExpr.Unary(SqlUnaryOperator.Not, predicate) else predicate
    }
}

/** Use the normalized comparison, including explicit inequality, for a quantified query. */
private fun quantifiedOperator(kind: String): SqlQuantifiedComparisonOperator = when (kind) {
    "EQ" -> SqlQuantifiedComparisonOperator.Equal
    "NOT_EQ" -> SqlQuantifiedComparisonOperator.NotEqual
    "LT" -> SqlQuantifiedComparisonOperator.LessThan
    "LT_EQ" -> SqlQuantifiedComparisonOperator.LessThanEqual
    "GT" -> SqlQuantifiedComparisonOperator.GreaterThan
    "GT_EQ" -> SqlQuantifiedComparisonOperator.GreaterThanEqual
    else -> error("Unsupported quantified comparison $kind")
}

/** Preserve tuple position and source identity independently of the nested query's parameters. */
internal fun KTableForCondition<*>.cachedTupleMembership(
    site: String, fields: Array<out Field>, query: KSelectable<*>, negated: Boolean
): SqlExpr {
    val columns = fields.mapIndexed { index, field ->
        checkNotNull(predicateOperand(field, site, LEFT_COLUMN + index))
    }
    val tuple = CompiledSqlAstCache.functionExpression(site, "predicate:tuple", columns) {
        SqlExpr.Tuple(buildList { addAll(columns) })
    }
    return queryPredicate(site, "IN", tuple, query, negated)
}

/** Import nested parameters before reusing EXISTS, just like IN and scalar comparisons. */
internal fun KTableForCondition<*>.cachedExists(site: String, value: KSelectable<*>, negated: Boolean): SqlExpr {
    val query = materializePredicateQuery(value)
    return reusePredicate(site, "exists:$negated", listOf(SqlExpr.Subquery(query))) {
        SqlExpr.ExistsPredicate(query, withNot = negated)
    }
}

/** Never retain raw SQL or literal data from a dynamic child in a shared parent. */
private fun reusePredicate(site: String, shape: String, args: List<SqlExpr>, build: () -> SqlExpr): SqlExpr =
    CompiledSqlAstCache.functionExpression(
        site, "predicate:$shape", args,
        canRetain = { operands -> operands.all { it.isReusablePredicate() } },
        factory = build
    )

/**
 * Accept only syntax whose data is externally bound. The walker visits nested queries, grouping,
 * ordering and function arguments. Also check alias metadata, which is not a rendered child.
 * Unsupported table forms and dialect-specific operators stay on the uncached path.
 */
private fun SqlExpr.isReusablePredicate(): Boolean {
    if (this is SqlExpr.Column || this is SqlExpr.Parameter || this === SqlExpr.NullLiteral) return true
    var safe = true
    SqlNodeWalker.walk(this) { node ->
        if (safe) safe = when (node) {
            is SqlExpr.Column, is SqlExpr.Parameter, SqlExpr.NullLiteral, is SqlExpr.Tuple,
            is SqlExpr.In, is SqlExpr.ExistsPredicate, is SqlExpr.Subquery -> true
            is SqlExpr.QuantifiedComparisonPredicate -> node.operator !is SqlQuantifiedComparisonOperator.UnsafeCustom
            is SqlExpr.Function -> node.builtinFunction != null
            is SqlExpr.Unary -> node.operator === SqlUnaryOperator.Not
            is SqlExpr.Binary -> node.operator !is SqlBinaryOperator.UnsafeCustom
            is SqlExpr -> false
            is SqlQuery.Select -> node.select.none {
                it is SqlSelectItem.Expr && it.metadata != null && it.metadata?.expression != it.expr
            }
            is SqlTable.Ident -> node.matchRecognize == null && node.periodForMode == null && node.sample == null
            is SqlTable.Subquery -> node.matchRecognize == null
            is SqlTable -> node is SqlTable.Join
            else -> true
        }
    }
    return safe
}
