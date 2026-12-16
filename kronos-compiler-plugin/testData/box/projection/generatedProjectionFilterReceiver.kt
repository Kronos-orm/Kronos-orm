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
import com.kotlinorm.interfaces.KPojo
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
