/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.functions

import com.kotlinorm.utils.PlatformThreadLocal

import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.orm.sql.toSqlExpr
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlCaseBranch
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlWindow

object KronosFunctionExpressions {
    private val qualifyFieldArgs = PlatformThreadLocal { false }

    fun <T> withQualifiedFieldArgs(block: () -> T): T {
        val previous = qualifyFieldArgs.get()
        qualifyFieldArgs.set(true)
        return try {
            block()
        } finally {
            qualifyFieldArgs.set(previous)
        }
    }

    /** Report whether compiler-created Field operands should retain their table qualifier. */
    internal fun fieldArgumentsAreQualified(): Boolean = qualifyFieldArgs.get()

    /**
     * Build the SQL expression for a resolved function name. Arithmetic renders as an operator
     * tree, and known built-ins keep their canonical identity for dialect-specific rendering.
     * Other names remain ordinary function calls, including registered custom SQL functions.
     */
    fun call(functionName: String, args: List<SqlExpr> = emptyList()): KronosFunctionExpr =
        KronosFunctionExpr(callExpression(functionName, args), functionName)

    /** Build SQL directly for nested operands that have no output label. */
    internal fun callExpression(functionName: String, args: List<SqlExpr>): SqlExpr {
        operatorExpr(functionName, args)?.let { return it }
        return namedFunctionExpression(functionName, args)
    }

    fun callArgs(functionName: String, args: List<Any?> = emptyList()): KronosFunctionExpr =
        call(functionName, args.map { it.asFunctionArgExpr() })

    /** Constructs an expression selected by the compiler from resolved Kotlin source. */
    fun conditional(kind: String, operands: List<Any?>): KronosFunctionExpr =
        KronosFunctionExpr(conditionalExpression(kind, operands.map { it.asFunctionArgExpr() }), kind)

    /** Reuse already-resolved operands without allocating a second list or intermediate label. */
    internal fun conditionalExpression(kind: String, args: List<SqlExpr>): SqlExpr =
        when (kind) {
            "CASE" -> SqlExpr.Case(
                args.dropLast(1).chunked(2) { SqlCaseBranch(it[0], it[1]) },
                args.last()
            )
            "NULL_SAFE_EQ", "NULL_SAFE_NE" -> nullableEquality(args, kind == "NULL_SAFE_EQ")
            "EQ", "NOT_EQ" -> SqlExpr.Binary(args.first(), equalityOperator(kind, args.last()), args.last())
            "BETWEEN", "NOT_BETWEEN" -> SqlExpr.Between(args[0], args[1], args[2], withNot = kind == "NOT_BETWEEN")
            "COALESCE" -> SqlExpr.Coalesce(args)
            "VALUE" -> args.single()
            else -> SqlExpr.Binary(args.first(), binaryOperator(kind), args.last())
        }

    private fun nullableEquality(args: List<SqlExpr>, equal: Boolean): SqlExpr.Binary {
        if (SqlExpr.NullLiteral in args) {
            val operand = if (args.first() == SqlExpr.NullLiteral) args.last() else args.first()
            return SqlExpr.Binary(operand, SqlBinaryOperator.Is(withNot = !equal), SqlExpr.NullLiteral)
        }
        return SqlExpr.Binary(args.first(), SqlBinaryOperator.IsDistinctFrom(withNot = equal), args.last())
    }

    private fun equalityOperator(kind: String, right: SqlExpr): SqlBinaryOperator = when {
        right == SqlExpr.NullLiteral -> SqlBinaryOperator.Is(withNot = kind == "NOT_EQ")
        kind == "EQ" -> SqlBinaryOperator.Equal
        else -> SqlBinaryOperator.NotEqual
    }

    private fun binaryOperator(kind: String): SqlBinaryOperator = when (kind) {
        "LT" -> SqlBinaryOperator.LessThan
        "LT_EQ" -> SqlBinaryOperator.LessThanEqual
        "GT" -> SqlBinaryOperator.GreaterThan
        "GT_EQ" -> SqlBinaryOperator.GreaterThanEqual
        "AND" -> SqlBinaryOperator.And
        "OR" -> SqlBinaryOperator.Or
        else -> error("Unknown conditional SQL operator $kind")
    }

    fun callWindowArgs(
        functionName: String,
        args: List<Any?> = emptyList(),
        window: SqlWindow? = null
    ): KronosFunctionExpr {
        val function = call(functionName, args.map { it.asFunctionArgExpr() })
        return window?.let { function.copy(expr = SqlExpr.Window(function.expr, it)) } ?: function
    }

    internal fun Any?.asFunctionArgExpr(): SqlExpr = when (this) {
        is SqlExpr -> this
        is KronosFunctionExpr -> expr
        is Field -> toSqlExpr(useTableAlias = qualifyFieldArgs.get())
        null -> SqlExpr.NullLiteral
        is Boolean -> SqlExpr.BooleanLiteral(this)
        is Number -> SqlExpr.NumberLiteral(toString())
        else -> SqlExpr.StringLiteral(toString())
    }

    /**
     * Build left-associative arithmetic for two or more operands. Keep operand order so
     * subtraction and division follow the same evaluation order as the written expression.
     */
    private fun operatorExpr(functionName: String, args: List<SqlExpr>): SqlExpr? {
        val operator = when (functionName.lowercase()) {
            "add" -> SqlBinaryOperator.Plus
            "sub" -> SqlBinaryOperator.Minus
            "mul" -> SqlBinaryOperator.Times
            "div" -> SqlBinaryOperator.Div
            "mod" -> SqlBinaryOperator.Mod
            else -> return null
        }
        if (args.size < 2) return null
        return args.drop(1).fold(args.first()) { left, right -> SqlExpr.Binary(left, operator, right) }
    }

}

/**
 * Resolve the dialect-independent identity without initializing the thread-local field
 * qualifier. Static projection initializers and ordinary calls must use the same spelling.
 */
internal fun namedFunctionExpression(functionName: String, args: List<SqlExpr>): SqlExpr.Function {
    val builtinFunction = SqlBuiltinFunction.fromDslName(functionName)
    return SqlExpr.Function(
        name = SqlIdentifier.of(builtinFunction?.standardSqlName ?: functionName),
        args = args,
        builtinFunction = builtinFunction
    )
}
