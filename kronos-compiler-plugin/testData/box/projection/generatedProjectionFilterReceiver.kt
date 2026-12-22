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

// Verifies filter exposes generated projection aliases and creates a derived-query predicate layer.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.filter
import com.kotlinorm.orm.select.map
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable

@Table("tb_projection_filter_receiver")
data class ProjectionFilterReceiverUser(
    var id: Int? = null,
    var username: String? = null,
) : KPojo

private fun conditionalQuery(): SqlQuery.Select =
    ProjectionFilterReceiverUser().map {
        [
            (it.username?.lowercase() ?: "guest") to "display",
            (if (it.id == null) 0 else 1).alias("present"),
            (when {
                it.id == null -> "missing"
                it.id < 18 -> "young"
                else -> "older"
            }).alias("category"),
        ]
    }.filter { it.display == "ada" }.toSqlQuery() as SqlQuery.Select

private fun conditionalProjection(): String? {
    val statement = conditionalQuery()
    val source = statement.from.singleOrNull() as? SqlTable.Subquery
        ?: return "Fail: expected a derived filter source, got ${statement.from}"
    val inner = source.query as SqlQuery.Select
    val items = inner.select.map { it as SqlSelectItem.Expr }
    val aliases = items.map { it.metadata?.outputName ?: it.alias }
    if (aliases != listOf("display", "present", "category")) return "Fail: conditional aliases $aliases"
    val display = items[0].expr as? SqlExpr.Coalesce ?: return "Fail: expected COALESCE, got ${items[0]}"
    val lower = display.items.first() as? SqlExpr.Function
    val present = items[1].expr as? SqlExpr.Case
    val category = items[2].expr as? SqlExpr.Case
    val filter = statement.where as? SqlExpr.Binary ?: return "Fail: derived filter was ${statement.where}"
    return listOfNotNull(
        expectProjectionFilter(lower?.builtinFunction == SqlBuiltinFunction.Lowercase) { "lower was $lower" },
        expectProjectionFilter(display.items.last() == SqlExpr.StringLiteral("guest")) { "fallback was $display" },
        expectProjectionFilter(present?.branches?.size == 1) { "if expression was $present" },
        expectProjectionFilter(category?.branches?.map { it.then } ==
            listOf(SqlExpr.StringLiteral("missing"), SqlExpr.StringLiteral("young"))) { "when branches were $category" },
        expectProjectionFilter(category?.default == SqlExpr.StringLiteral("older")) { "when fallback was $category" },
        expectProjectionFilter((filter.left as? SqlExpr.Column)?.columnName == "display") { "filter was $filter" },
        expectProjectionFilter(filter.right is SqlExpr.Parameter) { "filter value was ${filter.right}" },
    ).firstOrNull()
}

fun box(): String {
    with(Kronos) {
        fieldNamingStrategy = lineHumpNamingStrategy
        tableNamingStrategy = lineHumpNamingStrategy
    }

    checkNullableLetComparison("abc", null)
    checkSafeStringProjection()
    checkSubjectProjection()
    checkClosedRangeProjection(18)
    checkJoinedProjection()
    conditionalProjection()?.let { return it }
    val statement = ProjectionFilterReceiverUser()
        .select { [it.id.alias("uid"), it.username.alias("displayName")] }
        .filter { it.uid == 7 }
        .toSqlQuery() as SqlQuery.Select

    val source = statement.from.singleOrNull() as? SqlTable.Subquery
        ?: return "Fail: outer source was ${statement.from}"
    val inner = source.query as? SqlQuery.Select
        ?: return "Fail: inner query was ${source.query}"
    val where = statement.where as? SqlExpr.Binary
        ?: return "Fail: outer where was ${statement.where}"
    val whereColumn = where.left as? SqlExpr.Column
        ?: return "Fail: outer where left was ${where.left}"
    val innerOutputNames = inner.select.map { (it as? SqlSelectItem.Expr)?.metadata?.outputName }

    val failures = listOfNotNull(
        expectProjectionFilter(innerOutputNames == listOf("uid", "displayName")) {
            "inner output names were $innerOutputNames"
        },
        expectProjectionFilter(where.operator == SqlBinaryOperator.Equal) {
            "outer where operator was ${where.operator}"
        },
        expectProjectionFilter(whereColumn.tableName == "q") {
            "outer where table was ${whereColumn.tableName}"
        },
        expectProjectionFilter(whereColumn.columnName == "uid") {
            "outer where column was ${whereColumn.columnName}"
        },
        expectProjectionFilter(where.right is SqlExpr.Parameter) {
            "outer where right was ${where.right}"
        },
    )

    return failures.firstOrNull() ?: "OK"
}

inline fun expectProjectionFilter(condition: Boolean, message: () -> String): String? =
    if (condition) null else "Fail: ${message()}"

private fun checkSafeStringProjection() {
    // No Kotlin substring can be evaluated against the empty model. Both calls must reach SQL.
    val statement = ProjectionFilterReceiverUser().map {
        [
            it.username?.substring(0).alias("tail"),
            it.username?.substring(1, 4).alias("part"),
            it.username?.replace("a", "A", false).alias("normalized"),
            it.username?.length.alias("width"),
        ]
    }.toSqlQuery() as SqlQuery.Select
    val functions = statement.select.map { (it as SqlSelectItem.Expr).expr as SqlExpr.Function }
    check(functions.map { it.builtinFunction } == listOf(
        SqlBuiltinFunction.Substring, SqlBuiltinFunction.Substring, SqlBuiltinFunction.Replace, SqlBuiltinFunction.Length
    )) { functions }
    check(functions.all { (it.args.first() as SqlExpr.Column).columnName == "username" }) { functions }
    val tailStart = functions[0].args[1] as SqlExpr.Binary
    check(tailStart.operator == SqlBinaryOperator.Plus) { tailStart }
    check(tailStart.left == SqlExpr.NumberLiteral("0")) { tailStart }
    check(tailStart.right == SqlExpr.NumberLiteral("1")) { tailStart }
    val width = functions[1].args[2] as SqlExpr.Binary
    check(width.operator == SqlBinaryOperator.Minus) { width }
    check(width.left == SqlExpr.NumberLiteral("4") && width.right == SqlExpr.NumberLiteral("1")) { width }
    check(functions[2].args.drop(1) == listOf(SqlExpr.StringLiteral("a"), SqlExpr.StringLiteral("A")))
}

private fun checkSubjectProjection() {
    val statement = ProjectionFilterReceiverUser().map {
        [
            (when (it.id) {
                null -> "missing"
                0 -> "zero"
                else -> "other"
            }).alias("classification"),
            (!(it.username == "hidden")).alias("visible"),
        ]
    }.toSqlQuery() as SqlQuery.Select
    val category = (statement.select.first() as SqlSelectItem.Expr).expr as SqlExpr.Case
    check(category.branches.map { it.then } == listOf(SqlExpr.StringLiteral("missing"), SqlExpr.StringLiteral("zero")))
    check(category.default == SqlExpr.StringLiteral("other"))
    val visible = (statement.select.last() as SqlSelectItem.Expr).expr as SqlExpr.Binary
    check(visible.operator == SqlBinaryOperator.IsDistinctFrom()) { visible }
    check((visible.left as SqlExpr.Column).columnName == "username")
}

private fun checkJoinedProjection() {
    val joined = ProjectionFilterReceiverUser().join(ProjectionFilterReceiverUser()) { parent, child ->
        val source = leftJoin { parent.id == child.id }
        source.map { [parent.username.alias("parentName"), child.username.alias("childName")] }
    }
    val statement = joined.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    val output = statement.select.map { it as SqlSelectItem.Expr }
    check(output.map { it.metadata?.outputName ?: it.alias } == listOf("parentName", "childName")) { output }
    val columns = output.map { it.expr as SqlExpr.Column }
    check(columns.map { it.columnName } == listOf("username", "username")) { columns }
    check(columns.first().tableName != columns.last().tableName) { columns }
}

private fun checkNullableLetComparison(value: String, missing: String?) {
    val statement = ProjectionFilterReceiverUser().map { row ->
        [
            row.username?.let { it == value }.alias("matches"),
            row.username?.let { name -> missing == name }.alias("absent"),
            row.username?.let { name -> name != missing }.alias("present")
        ]
    }.toSqlQuery() as SqlQuery.Select
    val expressions = statement.select.map { (it as SqlSelectItem.Expr).expr }
    check((expressions[0] as SqlExpr.Binary).operator == SqlBinaryOperator.Equal)
    check((expressions[1] as SqlExpr.Case).default == SqlExpr.BooleanLiteral(false))
    check((expressions[2] as SqlExpr.Case).default == SqlExpr.BooleanLiteral(true))
    val filtered = ProjectionFilterReceiverUser().filter { row -> row.username?.let { it == value } }
        .map { it.id }.toSqlQuery() as SqlQuery.Select
    val predicate = filtered.where as SqlExpr.Binary
    check(predicate.operator == SqlBinaryOperator.Equal)
    check(predicate.right is SqlExpr.Parameter)
}

/**
 * The bounds and the tested expression are separate SQL operands. A subject-based when
 * must keep the COALESCE expression, and a negated range must invert only BETWEEN.
 */
private fun checkClosedRangeProjection(minimum: Int) {
    val statement = ProjectionFilterReceiverUser().map {
        [
            (when (it.id ?: 0) {
                in minimum..65 -> "adult"
                else -> "other"
            }).alias("category"),
            (if ((it.id ?: 0) !in 1..10) 1 else 0).alias("outside"),
        ]
    }.toSqlQuery() as SqlQuery.Select
    // Inspect the expression tree to catch an accidental Kotlin evaluation on the model.
    val tests = statement.select.map {
        val branch = (it as SqlSelectItem.Expr).expr as SqlExpr.Case
        branch.branches.single().`when` as SqlExpr.Between
    }
    check(tests.all { it.expr is SqlExpr.Coalesce })
    check(tests[0] == SqlExpr.Between(tests[0].expr, SqlExpr.NumberLiteral("18"), SqlExpr.NumberLiteral("65")))
    check(tests[1] == SqlExpr.Between(tests[1].expr, SqlExpr.NumberLiteral("1"), SqlExpr.NumberLiteral("10"), withNot = true))
}
