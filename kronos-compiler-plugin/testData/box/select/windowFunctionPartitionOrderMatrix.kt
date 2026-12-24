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

// Verifies window partition and order variants are lowered into syntax window expressions.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.functions.bundled.exts.MathFunctions.abs
import com.kotlinorm.functions.bundled.exts.OrderedSetFunctions.percentileCont
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.types.ToSelect

@Table(name = "tb_select_window_matrix")
data class WindowMatrixOrder(
    var id: Int? = null,
    var userId: Int? = null,
    var createdAt: Int? = null,
    var amount: Int? = null,
) : KPojo

fun WindowMatrixOrder.collectWindowMatrixItems(block: ToSelect<WindowMatrixOrder, Any?>): List<SqlSelectItem> {
    val result = mutableListOf<SqlSelectItem>()
    afterSelect {
        block!!(it)
        result += selectItems
    }
    return result
}

fun expectWindowMatrix(condition: Boolean, message: () -> String): String? =
    if (condition) null else "Fail: ${message()}"

/** Apply one naming strategy to filter, aggregate and partition checks in the same process. */
fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    verifyModifierReuse()
    verifyCapturedOrderKeys()
    verifyBoundWindowKeys()
    verifyRepeatedFilterBranch()
    verifyFilterEffects()
    verifyAggregateOrdering()
    return verifyWindowPartition()
}

/** Repeated execution must reuse the AST while preserving the FILTER callback's side effects. */
private fun verifyModifierReuse() {
    var evaluations = 0
    fun collect() = WindowMatrixOrder().collectWindowMatrixItems { row ->
        [
            count().filter {
                evaluations++
                row.id == row.userId
            }.over { partitionBy(row.amount); orderBy(row.createdAt.desc()) }.alias("filtered"),
            groupConcat(row.userId).orderBy(row.amount.desc(), row.id).alias("ordered"),
            percentileCont(0.5).withinGroup(row.amount.asc()).alias("grouped")
        ]
    }.map { (it as SqlSelectItem.Expr).expr }

    val first = collect()
    val second = collect()
    check(evaluations == 2)
    check(first.size == 3 && second.size == 3)
    for (index in first.indices) check(first[index] === second[index])
}

/**
 * The two comparisons must both contribute to the aggregate filter. The intervening
 * Kotlin side effect remains observable and must run once when collecting the callback.
 */
private fun verifyFilterEffects() {
    var effects = 0
    val combined = WindowMatrixOrder().collectWindowMatrixItems { row ->
        count().filter {
            row.userId == row.id
            effects++
            row.amount != row.createdAt
        }.over { orderBy(row.id) }.alias("combined")
    }.single() as SqlSelectItem.Expr
    // Inspect the function inside OVER rather than the enclosing window.
    val aggregate = (combined.expr as SqlExpr.Window).expr as SqlExpr.Function
    check(effects == 1)
    check((aggregate.filter as SqlExpr.Binary).operator == SqlBinaryOperator.And)
}

/**
 * Verify that window ordering, aggregate-local ordering, and WITHIN GROUP bind to
 * their own expressions. Explicit descending order must coexist with implicit ascending.
 */
private fun verifyAggregateOrdering() {
    val aggregates = WindowMatrixOrder().collectWindowMatrixItems {
        [
            count().filter { it.userId == it.id }.over { orderBy(it.id.desc()) }.alias("matched"),
            groupConcat(it.userId).orderBy(it.amount.desc(), it.id).alias("users"),
            percentileCont(0.5).withinGroup(it.amount.asc()).alias("median")
        ]
    }.map { (it as SqlSelectItem.Expr).expr }
    // Keep the assertion order aligned with the three selected expressions.
    val filtered = aggregates[0] as SqlExpr.Window
    check((filtered.expr as SqlExpr.Function).filter != null)
    check(filtered.window.orderBy.single().ordering == SqlOrdering.Desc)
    check((aggregates[1] as SqlExpr.Function).orderBy.map { it.ordering } == listOf(SqlOrdering.Desc, SqlOrdering.Asc))
    check(((aggregates[2] as SqlExpr.Function).withinGroup.single().expr as SqlExpr.Column).columnName == "amount")
}

/**
 * Check both a column and a function in PARTITION BY. Preserve their physical column
 * names, and inspect the independent ORDER BY entries for explicit and default directions.
 */
private fun verifyWindowPartition(): String {
    val item = WindowMatrixOrder().collectWindowMatrixItems {
        rowNumber()
            .over {
                partitionBy(it.userId, abs(it.amount))
                orderBy(it.createdAt.asc(), it.id)
            }
            .alias("rn")
    }.singleOrNull() as? SqlSelectItem.Expr ?: return "Fail: window item was not Expr"

    val windowExpr = item.expr as? SqlExpr.Window ?: return "Fail: expr was ${item.expr}"
    val window = windowExpr.window
    val partitionUser = window.partitionBy.getOrNull(0) as? SqlExpr.Column
    val partitionFunction = window.partitionBy.getOrNull(1) as? SqlExpr.Function
    val partitionFunctionColumn = partitionFunction?.args?.singleOrNull() as? SqlExpr.Column
    val ascOrder = window.orderBy.getOrNull(0)
    val ascColumn = ascOrder?.expr as? SqlExpr.Column
    val defaultOrder = window.orderBy.getOrNull(1)
    val defaultColumn = defaultOrder?.expr as? SqlExpr.Column

    // Include the actual lowered expression in each failure to identify the incorrect slot.
    val failures = listOfNotNull(
        expectWindowMatrix(item.alias == "rn") { "alias was ${item.alias}" },
        expectWindowMatrix(window.partitionBy.size == 2) { "partition size was ${window.partitionBy.size}" },
        expectWindowMatrix(partitionUser?.columnName == "user_id") { "partition user was ${partitionUser?.columnName}" },
        expectWindowMatrix(partitionFunction?.name?.last == "ABS") { "partition function was ${partitionFunction?.name}" },
        expectWindowMatrix(partitionFunctionColumn?.columnName == "amount") {
            "partition function column was ${partitionFunctionColumn?.columnName}"
        },
        expectWindowMatrix(window.orderBy.size == 2) { "order size was ${window.orderBy.size}" },
        expectWindowMatrix(ascColumn?.columnName == "created_at") { "asc column was ${ascColumn?.columnName}" },
        expectWindowMatrix(ascOrder?.ordering == SqlOrdering.Asc) { "asc ordering was ${ascOrder?.ordering}" },
        expectWindowMatrix(defaultColumn?.columnName == "id") { "default column was ${defaultColumn?.columnName}" },
        expectWindowMatrix(defaultOrder?.ordering == SqlOrdering.Asc) { "default ordering was ${defaultOrder?.ordering}" },
    )

    return failures.firstOrNull() ?: "OK"
}

/**
 * The standalone collector has no slot owner. Each invocation must render its
 * current fallback, including inside an ordered set and a window sort expression.
 */
private fun verifyCapturedOrderKeys() {
    fun collect(fallback: Int) = WindowMatrixOrder().collectWindowMatrixItems { row ->
        [
            rowNumber().over {
                partitionBy(row.userId ?: fallback)
                orderByDesc((row.amount ?: fallback).asc(), row.id)
            }.alias("ranked"),
            percentileCont(0.5).withinGroup((row.amount ?: fallback).desc()).alias("middle"),
            groupConcat(row.id).orderByDesc(row.amount ?: fallback).alias("ordered")
        ]
    }.map { (it as SqlSelectItem.Expr).expr }

    val first = collect(7)
    val second = collect(23)
    verifyOrderKeyValues(first, "7")
    verifyOrderKeyValues(second, "23")
}

/** The explicit ascending key overrides only its own window default. */
private fun verifyOrderKeyValues(items: List<SqlExpr>, expected: String) {
    val window = (items[0] as SqlExpr.Window).window
    val within = (items[1] as SqlExpr.Function).withinGroup.single()
    val aggregate = (items[2] as SqlExpr.Function).orderBy.single()
    check(window.orderBy.map { it.ordering } == listOf(SqlOrdering.Asc, SqlOrdering.Desc))
    check(within.ordering == SqlOrdering.Desc)
    check(aggregate.ordering == SqlOrdering.Desc)
    val keys = listOf(window.partitionBy.single(), window.orderBy.first().expr, within.expr, aggregate.expr)
    check(keys.all { (it as SqlExpr.Coalesce).items.last() == SqlExpr.NumberLiteral(expected) })
}

/** A dynamic Kotlin choice changes FILTER without changing its call site. */
private fun verifyRepeatedFilterBranch() {
    fun collect(byUser: Boolean): SqlExpr.Binary {
        val item = WindowMatrixOrder().collectWindowMatrixItems { row ->
            count().filter {
                if (byUser) row.userId == row.id else row.createdAt == row.id
            }.alias("matches")
        }.single() as SqlSelectItem.Expr
        return (item.expr as SqlExpr.Function).filter as SqlExpr.Binary
    }
    check((collect(true).left as SqlExpr.Column).columnName == "user_id")
    check((collect(false).left as SqlExpr.Column).columnName == "created_at")
}

/**
 * A query-owned window binds both keys. Reusing the call site must keep their
 * SQL declaration order and refresh their values independently on each execution.
 */
private fun verifyBoundWindowKeys() {
    fun plan(partition: Int, ordering: Int) = WindowMatrixOrder().select { row ->
        rowNumber().over {
            partitionBy(row.userId ?: partition)
            orderByDesc(row.amount ?: ordering, row.id.asc())
        }.alias("ranked")
    }.build(CompilerTestDataSourceWrapper).atomicTask

    val first = plan(37, 41)
    val next = plan(43, 47)
    check(first.sql == next.sql)
    check(first.paramMap.values.toList() == listOf(37, 41))
    check(next.paramMap.values.toList() == listOf(43, 47))
}
