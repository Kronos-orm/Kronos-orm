/**
 * Copyright 2022-2026 kronos-orm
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

// Verifies select projection lowering for arithmetic operators, string concat, and nested functions.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.functions.bundled.exts.StringFunctions.concat
import com.kotlinorm.functions.bundled.exts.StringFunctions.trim
import com.kotlinorm.functions.bundled.exts.StringFunctions.upper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.types.ToSelect

@Table(name = "tb_select_operator_matrix")
data class OperatorMatrixSelectUser(
    var id: Int? = null,
    var name: String? = null,
    var score: Int = 0,
) : KPojo

fun OperatorMatrixSelectUser.collectMatrixItems(block: ToSelect<OperatorMatrixSelectUser, Any?>): List<SqlSelectItem> {
    val result = mutableListOf<SqlSelectItem>()
    afterSelect {
        block!!(it)
        result += selectItems
    }
    return result
}

fun exprAt(items: List<SqlSelectItem>, index: Int): SqlExpr? =
    (items.getOrNull(index) as? SqlSelectItem.Expr)?.expr

fun binaryAt(items: List<SqlSelectItem>, index: Int): SqlExpr.Binary? =
    exprAt(items, index) as? SqlExpr.Binary

fun functionAt(items: List<SqlSelectItem>, index: Int): SqlExpr.Function? =
    exprAt(items, index) as? SqlExpr.Function

fun expectSelectMatrix(condition: Boolean, message: () -> String): String? =
    if (condition) null else "Fail: ${message()}"

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    verifyProjectionSlots()
    verifySubjectRanges()
    verifyNullableComparisons()
    verifyReversedOperators()
    val items = OperatorMatrixSelectUser().collectMatrixItems {
        [
            it.score - 2,
            it.score * 3,
            it.score / 4,
            it.name + "-x",
            upper(it.name).alias("upperName"),
            concat(it.name, "-", it.name).alias("joined"),
            upper(trim(it.name)).alias("normalized")
        ]
    }
    val sub = binaryAt(items, 0)
    val mul = binaryAt(items, 1)
    val div = binaryAt(items, 2)
    val concat = functionAt(items, 3)
    val upperItem = items.getOrNull(4) as? SqlSelectItem.Expr
    val upper = upperItem?.expr as? SqlExpr.Function
    val joinedItem = items.getOrNull(5) as? SqlSelectItem.Expr
    val joined = joinedItem?.expr as? SqlExpr.Function
    val normalizedItem = items.getOrNull(6) as? SqlSelectItem.Expr
    val normalized = normalizedItem?.expr as? SqlExpr.Function
    val normalizedArgument = normalized?.args?.singleOrNull() as? SqlExpr.Function

    val failures = listOfNotNull(
        expectSelectMatrix(items.size == 7) { "size was ${items.size}" },
        expectSelectMatrix(sub?.operator == SqlBinaryOperator.Minus) { "sub operator was ${sub?.operator}" },
        expectSelectMatrix((sub?.left as? SqlExpr.Column)?.columnName == "score") { "sub field was ${sub?.left}" },
        expectSelectMatrix(mul?.operator == SqlBinaryOperator.Times) { "mul operator was ${mul?.operator}" },
        expectSelectMatrix((mul?.left as? SqlExpr.Column)?.columnName == "score") { "mul field was ${mul?.left}" },
        expectSelectMatrix(div?.operator == SqlBinaryOperator.Div) { "div operator was ${div?.operator}" },
        expectSelectMatrix((div?.left as? SqlExpr.Column)?.columnName == "score") { "div field was ${div?.left}" },
        expectSelectMatrix(concat?.name?.last == "CONCAT") { "concat function was ${concat?.name}" },
        expectSelectMatrix((concat?.args?.getOrNull(0) as? SqlExpr.Column)?.columnName == "name") {
            "concat first arg was ${concat?.args}"
        },
        expectSelectMatrix(upperItem?.alias == "upperName") { "upper alias was ${upperItem?.alias}" },
        expectSelectMatrix(upper?.name?.last == "UPPER") { "upper function was ${upper?.name}" },
        expectSelectMatrix((upper?.args?.singleOrNull() as? SqlExpr.Column)?.columnName == "name") {
            "upper arg was ${upper?.args}"
        },
        expectSelectMatrix(joinedItem?.alias == "joined") { "joined alias was ${joinedItem?.alias}" },
        expectSelectMatrix(joined?.name?.last == "CONCAT") { "joined function was ${joined?.name}" },
        expectSelectMatrix((joined?.args?.getOrNull(0) as? SqlExpr.Column)?.columnName == "name") {
            "joined first arg was ${joined?.args}"
        },
        expectSelectMatrix((joined?.args?.getOrNull(2) as? SqlExpr.Column)?.columnName == "name") {
            "joined third arg was ${joined?.args}"
        },
        expectSelectMatrix(normalized?.name?.last == "UPPER") { "nested function was ${normalized?.name}" },
        expectSelectMatrix(normalizedArgument?.name?.last == "TRIM") {
            "nested function argument was ${normalized?.args}"
        },
        expectSelectMatrix((normalizedArgument?.args?.singleOrNull() as? SqlExpr.Column)?.columnName == "name") {
            "nested function column was ${normalizedArgument?.args}"
        },
        expectSelectMatrix(normalizedItem?.alias == "normalized") { "nested function alias was ${normalizedItem?.alias}" },
    )

    val reusableProjection: ToSelect<OperatorMatrixSelectUser, Any?> = {
        [upper(trim(it.name)).alias("normalized")]
    }
    val firstCached = OperatorMatrixSelectUser().collectMatrixItems(reusableProjection)
    val secondCached = OperatorMatrixSelectUser().collectMatrixItems(reusableProjection)
    val firstCachedExpression = exprAt(firstCached, 0)
    val secondCachedExpression = exprAt(secondCached, 0)
    if (firstCachedExpression !== secondCachedExpression) {
        return "Fail: repeated nested SQL function call-site did not reuse its syntax AST"
    }

    var suffix = "-first"
    val capturedProjection: ToSelect<OperatorMatrixSelectUser, Any?> = {
        [concat(it.name, suffix).alias("captured")]
    }
    val firstCaptured = OperatorMatrixSelectUser().collectMatrixItems(capturedProjection)
    suffix = "-second"
    val secondCaptured = OperatorMatrixSelectUser().collectMatrixItems(capturedProjection)
    val firstCapturedFunction = exprAt(firstCaptured, 0) as? SqlExpr.Function
    val secondCapturedFunction = exprAt(secondCaptured, 0) as? SqlExpr.Function
    if (firstCapturedFunction === secondCapturedFunction ||
        (firstCapturedFunction?.args?.lastOrNull() as? SqlExpr.StringLiteral)?.string != "-first" ||
        (secondCapturedFunction?.args?.lastOrNull() as? SqlExpr.StringLiteral)?.string != "-second"
    ) {
        return "Fail: captured Kotlin value entered or reused the shared SQL AST cache"
    }

    return failures.firstOrNull() ?: "OK"
}

/**
 * A real SELECT owns bindings. Reusing one selector with new values must leave the SQL
 * unchanged and rebind every nested operand, including both possible CASE results.
 */
private fun verifyProjectionSlots() {
    fun query(suffix: String, delta: Int, low: Int, high: Int, inside: String, outside: String) =
        OperatorMatrixSelectUser().select {
            [
                upper(concat(it.name, suffix)).alias("label"),
                (it.score + delta).alias("adjusted"),
                (if (it.score in low..high) inside else outside).alias("bucket")
            ]
        }.build(CompilerTestDataSourceWrapper).atomicTask

    val first = query("suffix_one", 3, 5, 24, "yes_one", "no_one")
    val next = query("suffix_two", 7, 9, 36, "yes_two", "no_two")
    check(first.sql == next.sql)
    check("suffix_one" !in first.sql && "yes_one" !in first.sql)
    check(first.paramMap.values.toList() == listOf("suffix_one", 3, 5, 24, "yes_one", "no_one"))
    check(next.paramMap.values.toList() == listOf("suffix_two", 7, 9, 36, "yes_two", "no_two"))
}

/**
 * Reuse the subject in both tests. The negative range and the second comparison
 * must remain in source order after flattening the fallback CASE into one expression.
 */
private fun verifySubjectRanges() {
    val item = OperatorMatrixSelectUser().collectMatrixItems { user ->
        (when (user.score) {
            !in 1..9 -> "outside"
            4 -> "four"
            else -> "inside"
        }).alias("bucket")
    }.single() as SqlSelectItem.Expr
    check(item.alias == "bucket")
    val expression = item.expr as SqlExpr.Case
    val range = expression.branches.first().`when` as SqlExpr.Between
    check(range.withNot)
    check((range.expr as SqlExpr.Column).columnName == "score")
    check(range.start == SqlExpr.NumberLiteral("1"))
    check(range.end == SqlExpr.NumberLiteral("9"))
    check(expression.branches.map { it.then } == listOf(SqlExpr.StringLiteral("outside"), SqlExpr.StringLiteral("four")))
    check(expression.default == SqlExpr.StringLiteral("inside"))
}

/**
 * Safe let with a second database operand needs a nullable result even though
 * the inner comparison returns Boolean. Check the NULL guard on both polarities.
 */
private fun verifyNullableComparisons() {
    val items = OperatorMatrixSelectUser().collectMatrixItems { row ->
        [
            row.id?.let { key -> row.score == key }.alias("equalKey"),
            row.id?.let { key -> key != row.score }.alias("differentKey")
        ]
    }
    val comparisons = items.map { item ->
        val result = (item as SqlSelectItem.Expr).expr as SqlExpr.Case
        val guard = result.branches.single()
        check(guard.then == SqlExpr.NullLiteral)
        check(((guard.`when` as SqlExpr.Binary).left as SqlExpr.Column).columnName == "id")
        result.default as SqlExpr.Binary
    }
    check(comparisons.map { it.operator } == listOf(SqlBinaryOperator.IsDistinctFrom(true), SqlBinaryOperator.IsDistinctFrom(false)))
    check(comparisons.all { (it.right as SqlExpr.Column).columnName == "score" })
}

/** The noncommutative left operand may be a constant rather than a source column. */
private fun verifyReversedOperators() {
    val items = OperatorMatrixSelectUser().collectMatrixItems {
        [(100 - it.score).alias("remaining"), (100 / it.score).alias("ratio")]
    }
    val operators = items.map { (it as SqlSelectItem.Expr).expr as SqlExpr.Binary }
    check(operators.map { it.operator } == listOf(SqlBinaryOperator.Minus, SqlBinaryOperator.Div))
    check(operators.all { it.left == SqlExpr.NumberLiteral("100") })
    check(operators.all { (it.right as SqlExpr.Column).columnName == "score" })
}
