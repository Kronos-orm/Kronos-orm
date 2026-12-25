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

// Verifies `exists(query)` lowers to syntax EXISTS predicate.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForCondition.Companion.afterFilter
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToFilter

@Table(name = "tb_exists_user")
data class ExistsUser(
    var id: Int? = null,
    var name: String? = null,
) : KPojo

@Table(name = "tb_exists_order")
data class ExistsOrder(
    var id: Int? = null,
    var userId: Int? = null,
) : KPojo

fun existsWhere(user: ExistsUser, block: ToFilter<ExistsUser, Boolean?>): SqlExpr? {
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

    val condition = existsWhere(ExistsUser(id = 7)) {
        exists(ExistsOrder().select { order -> order.userId })
    } as? SqlExpr.ExistsPredicate

    // A correlated column is a SQL operand. Only the nested list contributes JDBC values.
    fun correlated(ids: List<Int?>) = ExistsUser().select().where { user ->
        exists(ExistsOrder().select { it.userId }.where { order ->
            order.userId == user.id && order.id in ids
        })
    }
    for (ids in listOf(listOf(17, 23), listOf(42))) {
        val query = correlated(ids)
        val statement = query.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
        val nested = (statement.where as? SqlExpr.ExistsPredicate)?.query as? SqlQuery.Select
        val equality = (nested?.where as? SqlExpr.Binary)?.left as? SqlExpr.Binary
        val local = equality?.left as? SqlExpr.Column
        val outer = equality?.right as? SqlExpr.Column
        if (local?.columnName != "user_id" || outer?.columnName != "id" || local.tableName == outer.tableName) {
            return "Fail: expected two correlated SQL columns, got $equality"
        }
        val parsed = query.build(CompilerTestDataSourceWrapper).atomicTask.parsed()
        if (parsed.jdbcParamList.toList() != ids) return "Fail: correlated bindings ${parsed.jdbcParamList.toList()}"
    }

    val failures = listOfNotNull(
        expect(condition?.withNot == false) { "exists not flag was ${condition?.withNot}" },
        expect(condition?.query is SqlQuery.Select) { "query was ${condition?.query?.let { it::class.qualifiedName }}" },
    )

    return failures.firstOrNull() ?: "OK"
}

inline fun expect(condition: Boolean, message: () -> String): String? {
    return if (condition) null else "Fail: ${message()}"
}
