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
import com.kotlinorm.syntax.statement.SqlSelectItem

@Table("callback_exit")
data class ExitRow(val id: Int = 0, val enabled: Boolean = false, val visible: Boolean? = null) : KPojo

fun box(): String {
    nestedReceiver()
    elvisCondition()
    tryCondition(false)
    tryCondition(true)
    castOrFallback(9, SqlBinaryOperator.Equal, 9)
    castOrFallback("not an integer", SqlBinaryOperator.LessThan, 3)
    capturedRunBound()
    mixedRowAndRuntimeGuards(true)
    mixedRowAndRuntimeGuards(false)
    return "OK"
}

/**
 * Inside with(this), run inherits the lifted DSL receiver. Both scopes must be
 * resolved before the predicate can be emitted. A Unit-valued bracket selector
 * must still select only the requested column when attached to this query.
 */
private fun nestedReceiver() {
    val query = ExitRow().select { this[it.id] }.where { row ->
        with(this) { this.run { row.enabled } }
    }.toSqlQuery() as SqlQuery.Select
    // A false placeholder must not cause the callback to return a Kotlin constant.
    val predicate = query.where as SqlExpr.Binary
    check((predicate.left as SqlExpr.Column).columnName == "enabled")
    check(predicate.operator == SqlBinaryOperator.Equal)
    val result = query.select.single() as SqlSelectItem.Expr
    check((result.expr as SqlExpr.Column).columnName == "id")
}

/** Negating an Elvis predicate must preserve the column and its Boolean default inside COALESCE. */
private fun elvisCondition() {
    val query = ExitRow().select { it.id }.where { !(it.visible ?: false) }.toSqlQuery() as SqlQuery.Select
    val predicate = query.where as SqlExpr.Binary
    check(predicate.operator == SqlBinaryOperator.Equal)
    val items = (predicate.left as SqlExpr.Coalesce).items
    check((items.first() as SqlExpr.Column).columnName == "visible")
    check(items.last() == SqlExpr.BooleanLiteral(false))
}

/**
 * A try expression produces exactly one condition. The finally block must
 * execute once, even if the callback evaluates the catch arm instead.
 */
private fun tryCondition(fail: Boolean) {
    var visits = 0
    val query = ExitRow().select { it.id }.where {
        try {
            if (fail) error("use catch")
            it.id > 7
        } catch (_: IllegalStateException) {
            it.id < 4
        } finally {
            visits++
        }
    }.toSqlQuery() as SqlQuery.Select
    // The comparison depends on the taken path, never on the placeholder id.
    check(visits == 1)
    val result = query.where as SqlExpr.Binary
    val expected = if (fail) SqlBinaryOperator.LessThan else SqlBinaryOperator.GreaterThan
    check(result.operator == expected)
}

/**
 * A Kotlin Boolean in the first guard still participates in SQL CASE when
 * another guard reads a database column. Both alternatives retain their order.
 */
private fun mixedRowAndRuntimeGuards(skip: Boolean) {
    val query = ExitRow().select { it.id }.where {
        when {
            skip -> false
            it.id > 0 -> true
            else -> null
        }
    }.toSqlQuery() as SqlQuery.Select
    // The captured guard is a Boolean literal, while the second guard is a SQL comparison.
    val predicate = query.where as SqlExpr.Case
    check(predicate.branches.first().`when` == SqlExpr.BooleanLiteral(skip))
    check((predicate.branches.last().`when` as SqlExpr.Binary).operator == SqlBinaryOperator.GreaterThan)
    check(predicate.default == SqlExpr.NullLiteral)
}

/**
 * A Kotlin cast on a captured operand must execute inside the source try block.
 * When it fails only the catch arm may bind a value. No finally block is required.
 */
private fun castOrFallback(input: Any, expected: SqlBinaryOperator, bound: Int) {
    val task = ExitRow().select { it.id }.where { row ->
        try {
            row.id == (input as Int)
        } catch (_: ClassCastException) {
            row.id < 3
        }
    }.build(CompilerTestDataSourceWrapper).atomicTask
    val condition = (task.statement as SqlQuery.Select).where as SqlExpr.Binary
    check(condition.operator == expected)
    check((condition.left as SqlExpr.Column).columnName == "id")
    check(task.parsed().jdbcParamList.toList() == listOf(bound))
}

/**
 * A Kotlin run inside a Boolean tree may bind a local when its initializer is
 * independent of the row. Both SQL leaves must remain, in source parameter order.
 */
private fun capturedRunBound() {
    var reads = 0
    val task = ExitRow().select { it.id }.where { row ->
        row.id >= 2 && run {
            reads++
            val upper = reads + 5
            row.id < upper
        }
    }.build(CompilerTestDataSourceWrapper).atomicTask
    val group = (task.statement as SqlQuery.Select).where as SqlExpr.Binary
    check(group.operator == SqlBinaryOperator.And)
    check((group.left as SqlExpr.Binary).operator == SqlBinaryOperator.GreaterThanEqual)
    check((group.right as SqlExpr.Binary).operator == SqlBinaryOperator.LessThan)
    check(task.parsed().jdbcParamList.toList() == listOf(2, 6))
    check(reads == 1)
}
