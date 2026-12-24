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
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("predicate_item")
data class PredicateItem(val id: Int = 0, val label: String = "") : KPojo

private data class Rule(val number: Int, val term: String)

private val rules = listOf(Rule(42, "blue"))

fun box(): String {
    nestedDirectMatchers()
    mappedEquality()
    mappedRangeValues()
    mappedPatternNegation()
    mappedTextNegation()
    return "OK"
}

/**
 * A negated disjunction inside any must become a conjunction of negative LIKE
 * leaves. Spell out ignoreCase to exercise the standard Kotlin overloads.
 */
private fun nestedDirectMatchers() {
    val terms = listOf("east", "west")
    val query = PredicateItem().select { it.id }.where { row ->
        terms.any { term -> !(row.label.startsWith(term, false) || row.label.endsWith(term, false)) }
    }.toSqlQuery() as SqlQuery.Select
    val group = query.where as SqlExpr.Binary
    check(group.operator == SqlBinaryOperator.Or)
    // Inner negation leaves the outer any connector intact for both elements.
    for (pair in listOf(group.left, group.right)) {
        check(pair is SqlExpr.Binary && pair.operator == SqlBinaryOperator.And)
        check((pair.left as SqlExpr.Like).withNot)
        check((pair.right as SqlExpr.Like).withNot)
    }
}

/**
 * Exercise both polarities of each equality operator. A single element keeps
 * quantifier grouping out of the resulting SQL so the leaf operators are visible.
 */
private fun mappedEquality() {
    val positive = PredicateItem().select { it.id }.where { row ->
        rules.all { row.id == it.number || row.id != it.number }
    }.toSqlQuery() as SqlQuery.Select
    val negative = PredicateItem().select { it.id }.where { row ->
        rules.none { row.id == it.number || row.id != it.number }
    }.toSqlQuery() as SqlQuery.Select
    // Inverting the group must invert both equality leaves, but only once.
    val match = positive.where as SqlExpr.Binary
    check(match.operator == SqlBinaryOperator.Or)
    check((match.left as SqlExpr.Binary).operator == SqlBinaryOperator.Equal)
    check((match.right as SqlExpr.Binary).operator == SqlBinaryOperator.NotEqual)
    val inverse = negative.where as SqlExpr.Binary
    check(inverse.operator == SqlBinaryOperator.And)
    check((inverse.left as SqlExpr.Binary).operator == SqlBinaryOperator.NotEqual)
    check((inverse.right as SqlExpr.Binary).operator == SqlBinaryOperator.Equal)
}

/** LIKE and REGEXP have dedicated negative SQL operators, unlike text helpers. */
private fun mappedPatternNegation() {
    val query = PredicateItem().select { it.id }.where { row ->
        rules.none { (row.label like it.term) && (row.label regexp it.term) }
    }.toSqlQuery() as SqlQuery.Select
    val result = query.where as SqlExpr.Binary
    check(result.operator == SqlBinaryOperator.Or)
    check((result.left as SqlExpr.Like).withNot)
    check((result.right as SqlExpr.Binary).operator == SqlBinaryOperator.NotRegexp)
}

/** A nested not must invert text and ordering predicates before combining the mapper results. */
private fun mappedTextNegation() {
    val query = PredicateItem().select { it.id }.where { row ->
        rules.any { !(row.label.contains(it.term) || row.id >= it.number) }
    }.toSqlQuery() as SqlQuery.Select
    val result = query.where as SqlExpr.Binary
    check(result.operator == SqlBinaryOperator.And)
    check((result.left as SqlExpr.Like).withNot)
    check((result.right as SqlExpr.Binary).operator == SqlBinaryOperator.LessThan)
}

/**
 * One literal and one property bind in each element's local range. SQL must keep
 * both copies of the lower bound, even though they share one source position.
 */
private fun mappedRangeValues() {
    val ranges = listOf(Rule(8, "first"), Rule(12, "second"))
    val plan = PredicateItem().select { it.id }.where { row ->
        ranges.any { row.id >= 3 && row.id < it.number }
    }.build(CompilerTestDataSourceWrapper).atomicTask
    val group = (plan.statement as SqlQuery.Select).where as SqlExpr.Binary
    check(group.operator == SqlBinaryOperator.Or)
    for (element in listOf(group.left, group.right)) {
        val range = element as SqlExpr.Binary
        check(range.operator == SqlBinaryOperator.And)
        check((range.left as SqlExpr.Binary).operator == SqlBinaryOperator.GreaterThanEqual)
        check((range.right as SqlExpr.Binary).operator == SqlBinaryOperator.LessThan)
    }
    check(plan.parsed().jdbcParamList.toList() == listOf(3, 8, 3, 12))

    val negated = PredicateItem().select { it.id }.where { row ->
        rules.none { row.id <= it.number }
    }.toSqlQuery() as SqlQuery.Select
    check((negated.where as SqlExpr.Binary).operator == SqlBinaryOperator.GreaterThan)
}
