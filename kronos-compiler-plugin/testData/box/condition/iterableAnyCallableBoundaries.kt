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

// Verifies PostgreSQL SqlScalarScope calls and no-lambda Iterable overloads stay outside Iterable predicate lowering.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForCondition.Companion.afterFilter
import com.kotlinorm.functions.bundled.exts.PostgresFunctions.all
import com.kotlinorm.functions.bundled.exts.PostgresFunctions.any
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.types.ToFilter

@Table(name = "tb_iterable_any_callable_boundary")
data class IterableAnyCallableBoundaryUser(
    var id: Int? = null,
) : KPojo

fun iterableAnyCallableBoundaryWhere(
    user: IterableAnyCallableBoundaryUser,
    block: ToFilter<IterableAnyCallableBoundaryUser, Boolean?>,
): SqlExpr? {
    var result: SqlExpr? = null
    user.afterFilter {
        sourceValues = user.toDataMap()
        block(it)
        result = sqlExpr
    }
    return result
}

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    verifyIterableOverloads()
    verifyIterableCaptureBoundaries()
    verifyIterableTextBoundaries()
    verifyBooleanGroupBoundaries()
    verifyKotlinControlFlow()
    verifyTextOverloads()
    val user = IterableAnyCallableBoundaryUser(id = 1)
    val anyActual = iterableAnyCallableBoundaryWhere(user) {
        it.id == any(listOf(1, 2))
    }
    val allActual = iterableAnyCallableBoundaryWhere(user) {
        it.id == all(listOf(1, 2))
    }
    val noLambdaAny = iterableAnyCallableBoundaryWhere(user) { emptyList<Int>().any() }
    val noLambdaNone = iterableAnyCallableBoundaryWhere(user) { emptyList<Int>().none() }

    val anyOperands = callableBoundaryOperands(anyActual)
    val allOperands = callableBoundaryOperands(allActual)

    val failures = listOfNotNull(
        expectCallableBoundary(anyOperands.operator == SqlBinaryOperator.Equal) {
            "ANY operator was ${anyOperands.operator}"
        },
        expectCallableBoundary(anyOperands.column?.columnName == "id") {
            "ANY field was ${anyOperands.column}"
        },
        expectCallableBoundary(anyOperands.function?.name?.last == "ANY") {
            "ANY function was ${anyOperands.function}"
        },
        expectCallableBoundary(allOperands.operator == SqlBinaryOperator.Equal) {
            "ALL operator was ${allOperands.operator}"
        },
        expectCallableBoundary(allOperands.column?.columnName == "id") {
            "ALL field was ${allOperands.column}"
        },
        expectCallableBoundary(allOperands.function?.name?.last == "ALL") {
            "ALL function was ${allOperands.function}"
        },
        expectCallableBoundary(noLambdaAny == null) {
            "Iterable.any() without a lambda produced $noLambdaAny"
        },
        expectCallableBoundary(noLambdaNone == null) {
            "Iterable.none() without a lambda produced $noLambdaNone"
        },
    )

    return failures.firstOrNull() ?: "OK"
}

data class CallableBoundaryOperands(
    val operator: SqlBinaryOperator?,
    val column: SqlExpr.Column?,
    val function: SqlExpr.Function?,
)

fun callableBoundaryOperands(expr: SqlExpr?): CallableBoundaryOperands {
    val binary = expr as? SqlExpr.Binary
    val operands = listOfNotNull(binary?.left, binary?.right)
    return CallableBoundaryOperands(
        binary?.operator,
        operands.filterIsInstance<SqlExpr.Column>().singleOrNull(),
        operands.filterIsInstance<SqlExpr.Function>().singleOrNull(),
    )
}

fun expectCallableBoundary(condition: Boolean, message: () -> String): String? =
    if (condition) null else "Fail: ${message()}"

@Table("iterable_boundary_row")
data class BoundaryRow(
    val number: Int = 4,
    val optional: Int? = null,
    val text: String = "blue",
    val prefix: String = "bl"
) : KPojo

private val Int.doubled: Int get() = this * 2

/**
 * A reusable callback can execute ordinary Kotlin. When no complete SQL translation
 * exists it must retain its Boolean result, without registering a parameter or a
 * partial condition in the receiver. Never attach these callbacks to a write.
 */
private fun kotlinOnly(expected: Boolean, predicate: ToFilter<BoundaryRow, Boolean?>) {
    val row = BoundaryRow()
    val scope = KTableForCondition<BoundaryRow>()
    scope.sourceValues = row.toDataMap()
    check(predicate(scope, row) == expected)
    check(scope.sqlExpr == null) { "Unexpected partial predicate: ${scope.sqlExpr}" }
    check(scope.parameterValues.isEmpty())
    check(scope.parameterFields.isEmpty())
}

/** Only an independent Iterable with a single expression can be expanded into SQL. */
private fun verifyIterableOverloads() {
    val numbers = listOf(2, 4, 6)
    var visits = 0
    kotlinOnly(true) { row ->
        numbers.any { item ->
            visits++
            item == row.number
        }
    }
    check(visits == 2)
    kotlinOnly(true) { row -> numbers.toTypedArray().any { row.number == it } }
    kotlinOnly(true) { row -> numbers.asSequence().any { row.number == it } }
    kotlinOnly(true) { row -> listOf(row.number).all { row.number == it } }
    kotlinOnly(true) { row -> numbers.any { row.number == it.doubled } }
    kotlinOnly(true) { row -> numbers.any { row.number == it + 2 } }
}

/** Element properties can bind values. Reversed, row-dependent or missing values cannot. */
private fun verifyIterableCaptureBoundaries() {
    val numbers = listOf(4)
    val terms = listOf("bl")
    kotlinOnly(true) { row -> numbers.any { it == row.number } }
    kotlinOnly(true) { row -> numbers.any { row.number + 1 > it } }
    kotlinOnly(true) { row -> numbers.any { row.number == row.text.length } }
    kotlinOnly(true) { row -> numbers.any { row.optional == null } }
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(row.prefix) } }
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(it.trim()) } }
    kotlinOnly(true) { row -> terms.any { row.text.trim().startsWith(it, false) } }
}

/** A Kotlin overload with case or offset semantics must not degrade into a plain SQL LIKE. */
private fun verifyIterableTextBoundaries() {
    val terms = listOf("BL")
    val ignoreCase = true
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(it, true) } }
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(it, ignoreCase) } }
    kotlinOnly(false) { row -> terms.any { row.text.startsWith(it, 1, false) } }
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(it.lowercase(), false) } }
    kotlinOnly(false) { row -> terms.any { row.text.isBlank() } }
    kotlinOnly(true) { terms.any { text -> text.startsWith(text) } }
}

/**
 * A matching first leaf cannot be kept when a later leaf needs Kotlin evaluation.
 * Verify short-circuit order and a nested receiver under both quantifier polarities.
 */
private fun verifyBooleanGroupBoundaries() {
    val terms = listOf("bl", "red")
    var checks = 0
    fun accepts(term: String): Boolean {
        checks++
        return term.length > 1
    }
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(it, false) && accepts(it) } }
    check(checks == 1)
    kotlinOnly(false) { row -> terms.none { row.text.startsWith(it, false) || accepts(it) } }
    check(checks == 1)
    kotlinOnly(true) { row -> terms.any { row.text.startsWith(it) && it.isNotBlank() } }
    kotlinOnly(false) { row -> terms.any { row.text.startsWith(it, false) && row.text.endsWith(it.trim(), false) } }
}

/**
 * A lifted run cannot move jumps or a local initializer that reads the row.
 * The surrounding SQL candidate must be abandoned as a unit, including its first leaf.
 */
private fun verifyKotlinControlFlow() {
    var reads = 0
    kotlinOnly(true) { row ->
        row.number > 0 && run {
            val local = row.number
            reads++
            row.text.length == local
        }
    }
    check(reads == 1)
    kotlinOnly(false) { row ->
        row.number > 0 && run {
            if (reads == 1) return@run false
            row.number > 1
        }
    }
    kotlinOnly(true) { row -> with(row.text) { length == row.number } }
    kotlinOnly(true) { row ->
        run {
            if (row.number == 4) return@run true
            row.number < 2
        }
    }
}

/** The single-predicate resolver must reject the same incompatible overloads as the mapper. */
private fun verifyTextOverloads() {
    val ignoreCase = true
    kotlinOnly(true) { it.text.startsWith("BL", true) }
    kotlinOnly(true) { it.text.endsWith("UE", ignoreCase) }
    kotlinOnly(true) { it.text.startsWith("lu", 1, false) }
    kotlinOnly(false) { it.text.isBlank() }
    kotlinOnly(true) { it.number in 2..it.text.length }
    kotlinOnly(true) { it.number in it.number..5 }
}
