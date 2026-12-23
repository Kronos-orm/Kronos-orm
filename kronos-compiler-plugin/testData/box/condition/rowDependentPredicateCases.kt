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
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("predicate_case")
data class PredicateCase(val id: Int = 0, val priority: Int? = null) : KPojo

fun box(): String {
    subjectWithNullableBranch()
    negatedSubject()
    negatedBranchResults()
    rowWithNullableFallback()
    localPrefixUnderNegation()
    negatedCapturedComparison(4, 6)
    negatedCapturedComparison(7, 6)
    return "OK"
}

/**
 * A subjectful when reads the nullable column once per SQL comparison. Its null
 * branch must test the column with IS NULL, not compare it with a bound value.
 */
private fun subjectWithNullableBranch() {
    val query = PredicateCase().select { it.id }.where {
        when (it.priority) {
            null -> false
            1 -> true
            else -> false
        }
    }.toSqlQuery() as SqlQuery.Select
    // The placeholder has a null priority. A local Kotlin evaluation would lose both branches.
    val predicate = query.where as SqlExpr.Case
    check(predicate.branches.map { it.then } == listOf(SqlExpr.BooleanLiteral(false), SqlExpr.BooleanLiteral(true)))
    val missing = predicate.branches.first().`when` as SqlExpr.Binary
    check((missing.left as SqlExpr.Column).columnName == "priority")
    check(missing.operator == SqlBinaryOperator.Is(withNot = false))
    check(missing.right == SqlExpr.NullLiteral)
    check(predicate.default == SqlExpr.BooleanLiteral(false))
}

/**
 * Negation of a subjectful when compares the complete SQL CASE with false.
 * A negated match condition would select the wrong arm on a missing priority.
 */
private fun negatedSubject() {
    val query = PredicateCase().select { it.id }.where {
        !(when (it.priority) {
            1 -> true
            else -> false
        })
    }.toSqlQuery() as SqlQuery.Select
    // Inspect the outer comparison separately from the unmodified branch value.
    val predicate = query.where as SqlExpr.Binary
    check(predicate.operator == SqlBinaryOperator.Equal)
    check(predicate.right == SqlExpr.BooleanLiteral(false))
    val result = predicate.left as SqlExpr.Case
    check(result.branches.single().then == SqlExpr.BooleanLiteral(true))
    check(result.default == SqlExpr.BooleanLiteral(false))
}

/**
 * A subjectless when must keep the first matching test, even when two ranges
 * overlap. Negation changes each branch result and leaves the guards untouched.
 */
private fun negatedBranchResults() {
    val query = PredicateCase().select { it.id }.where {
        !(when {
            it.id > 10 -> true
            it.id > 0 -> it.id < 5
            else -> false
        })
    }.toSqlQuery() as SqlQuery.Select
    // A nested fallback CASE is flattened into two ordered WHEN clauses.
    val predicate = query.where as SqlExpr.Case
    check(predicate.branches.size == 2)
    check(predicate.branches.all { (it.`when` as SqlExpr.Binary).operator == SqlBinaryOperator.GreaterThan })
    check(predicate.branches.first().then == SqlExpr.BooleanLiteral(false))
    check((predicate.branches.last().then as SqlExpr.Binary).operator == SqlBinaryOperator.GreaterThanEqual)
    check(predicate.default == SqlExpr.BooleanLiteral(true))
}

/** A row-dependent null arm must survive SQL generation even though a runtime null skips a filter. */
private fun rowWithNullableFallback() {
    val query = PredicateCase().select { it.id }.where {
        if (it.id > 0) it.priority == null else null
    }.toSqlQuery() as SqlQuery.Select
    val predicate = query.where as SqlExpr.Case
    check(predicate.default == SqlExpr.NullLiteral)
    check((predicate.branches.single().then as SqlExpr.Binary).operator == SqlBinaryOperator.Is(withNot = false))
}

/**
 * Inline a Kotlin run prefix inside a negated predicate. The initializer must be
 * evaluated once and the final comparison must reference the same local symbol.
 */
private fun localPrefixUnderNegation() {
    var reads = 0
    val query = PredicateCase().select { it.id }.where {
        !run {
            val minimum = ++reads
            it.id > minimum
        }
    }.toSqlQuery() as SqlQuery.Select
    // Negate the SQL comparison without duplicating the Kotlin side effect.
    check(reads == 1)
    val where = query.where as SqlExpr.Binary
    check(where.operator == SqlBinaryOperator.LessThanEqual)
    check((where.left as SqlExpr.Column).columnName == "id")
}

/** A captured comparison has no row operand. Bind its negated result as a Boolean literal. */
private fun negatedCapturedComparison(actual: Int, threshold: Int) {
    val query = PredicateCase().select { it.id }
        .where { !(actual > threshold) }.toSqlQuery() as SqlQuery.Select
    check(query.where == SqlExpr.BooleanLiteral(actual <= threshold)) { query }
}
