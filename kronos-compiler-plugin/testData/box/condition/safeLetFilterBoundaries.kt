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

import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToFilter

@Table("let_candidate")
data class LetCandidate(val name: String? = null, val backup: String? = null) : KPojo

fun box(): String {
    compareToLiteral()
    compareToMissing(null)
    compareToColumn()
    rejectForeignLetArguments()
    return "OK"
}

/** The lambda parameter can appear on the right. A non-null literal needs just one comparison. */
private fun compareToLiteral() {
    val query = LetCandidate().select { it.name }.where { row ->
        row.name?.let { "Ada" != it }
    }.toSqlQuery() as SqlQuery.Select
    val condition = query.where as SqlExpr.Binary
    check(condition.operator == SqlBinaryOperator.NotEqual)
    check((condition.left as SqlExpr.Column).columnName == "name")
    check(condition.right is SqlExpr.Parameter)
}

/** A null comparison argument cannot turn a skipped let into a successful equality. */
private fun compareToMissing(value: String?) {
    val query = LetCandidate().select { it.name }.where { row ->
        row.name?.let { value == it }
    }.toSqlQuery() as SqlQuery.Select
    val result = query.where as SqlExpr.Case
    check(result.branches.single().then == SqlExpr.NullLiteral)
    check(result.default == SqlExpr.BooleanLiteral(false))
}

/**
 * Null on the left skips let, while null on the right still participates in
 * Kotlin inequality. Keep both column identities in the generated CASE.
 */
private fun compareToColumn() {
    val query = LetCandidate().select { it.name }.where { row ->
        row.name?.let { name -> name != row.backup }
    }.toSqlQuery() as SqlQuery.Select
    val result = query.where as SqlExpr.Case
    val branch = result.branches.single()
    // The guard must test the receiver, never the opposite column.
    val guard = branch.`when` as SqlExpr.Binary
    check((guard.left as SqlExpr.Column).columnName == "name")
    check(guard.operator == SqlBinaryOperator.Is())
    check(branch.then == SqlExpr.NullLiteral)
    val comparison = result.default as SqlExpr.Binary
    check(comparison.operator == SqlBinaryOperator.IsDistinctFrom())
    check((comparison.right as SqlExpr.Column).columnName == "backup")
}

/** Invoke a callback without a database and ensure its ordinary Kotlin behavior remains observable. */
private fun ordinary(callback: ToFilter<LetCandidate, Boolean?>): Boolean? {
    val scope = KTableForCondition<LetCandidate>()
    val value = callback(scope, LetCandidate("Ada"))
    check(scope.sqlExpr == null) { "Unexpected SQL for Kotlin-only let: ${scope.sqlExpr}" }
    return value
}

/**
 * A stored predicate or an operand owned by another object must not be detached
 * from the original Kotlin evaluation. Verify that each callback runs once.
 */
private fun rejectForeignLetArguments() {
    var calls = 0
    val stored: (String) -> Boolean = { calls++; it == "Ada" }
    val captured = LetCandidate("Ada")
    check(ordinary { it.name?.let(stored) } == true)
    check(calls == 1)
    // A non-row receiver and a non-literal lambda argument cannot become SQL parameters.
    val local = captured.name
    check(ordinary { local?.let { name -> name == "Ada" } } == true)
    check(ordinary { row -> row.name?.let { name -> name == captured.name } } == true)
    check(ordinary { row -> row.name?.let { name -> name == "Ada".trim() } } == true)
}
