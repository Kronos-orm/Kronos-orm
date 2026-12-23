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

// Verifies that order-by DSL can hand off selectable scalar subqueries as sort items.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.dsl.KTableForSort.Companion.afterSort
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.types.ToSort

@Table(name = "tb_sort_subquery_user")
data class SortSubqueryUser(
    var id: Int? = null,
    var name: String? = null,
) : KPojo

@Table(name = "tb_sort_subquery_order")
data class SortSubqueryOrder(
    var id: Int? = null,
    var userId: Int? = null,
    var status: Int? = null,
) : KPojo

fun SortSubqueryUser.collectSortItems(block: ToSort<SortSubqueryUser, Any?>): List<KTableForSort.SortItem> {
    var result: List<KTableForSort.SortItem>? = null
    afterSort {
        block!!(it)
        result = sortedItems.toList()
    }
    return result ?: error("sort block did not run")
}

private fun directSubqueryOrder() {
    val query = SortSubqueryUser().select().orderBy { user ->
        [
            user.id,
            SortSubqueryOrder().select { order -> order.status }.where { order -> order.userId == 1 }.take(1).desc(),
            user.name.asc()
        ]
    }.toSqlQuery() as SqlQuery.Select
    check(query.orderBy.map { it.ordering } == listOf(SqlOrdering.Asc, SqlOrdering.Desc, SqlOrdering.Asc))
    check((query.orderBy.first().expr as SqlExpr.Column).columnName == "id")
    check((query.orderBy.last().expr as SqlExpr.Column).columnName == "name")
    val nested = (query.orderBy[1].expr as SqlExpr.Subquery).query as SqlQuery.Select
    check(nested.select.size == 1)
    check(nested.where is SqlExpr.Binary)
    check(nested.limit != null)
}

private fun wholeRowOrder() {
    val query = SortSubqueryUser().select().orderBy { user -> user.desc() }.toSqlQuery() as SqlQuery.Select
    check(query.orderBy.map { (it.expr as SqlExpr.Column).columnName } == listOf("id", "name"))
    check(query.orderBy.map { it.ordering } == listOf(SqlOrdering.Desc, SqlOrdering.Desc))
    val ascending = SortSubqueryUser().select().orderBy { it }.toSqlQuery() as SqlQuery.Select
    check(ascending.orderBy.map { it.ordering } == listOf(SqlOrdering.Asc, SqlOrdering.Asc))
}

private fun mixedSortSources() {
    val query = SortSubqueryUser().select().orderBy {
        listOf(it.name.desc(), "length(name)".asc(), it.id)
    }.toSqlQuery() as SqlQuery.Select
    check(query.orderBy.map { it.ordering } == listOf(SqlOrdering.Desc, SqlOrdering.Asc, SqlOrdering.Asc))
    check((query.orderBy[1].expr as SqlExpr.UnsafeRaw).sql == "length(name)")
    val manual = SortSubqueryUser().select().orderBy {
        addSortExpression(SqlExpr.NumberLiteral("1"), SqlOrdering.Desc)
    }.toSqlQuery() as SqlQuery.Select
    check(manual.orderBy.single().expr == SqlExpr.NumberLiteral("1"))
    check(manual.orderBy.single().ordering == SqlOrdering.Desc)
}

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    directSubqueryOrder()
    wholeRowOrder()
    mixedSortSources()

    val items = SortSubqueryUser().collectSortItems {
        SortSubqueryOrder()
            .select { order -> order.status }
            .where { order -> order.userId == 1 }
            .take(1)
            .desc()
    }

    val item = items.singleOrNull() as? KTableForSort.SortItem.SelectableItem

    val failures = listOfNotNull(
        expect(item != null) { "item was ${items.singleOrNull()?.let { it::class.qualifiedName }}" },
        expect(item?.ordering == SqlOrdering.Desc) { "sort type was ${item?.ordering}" },
        expect(item?.query?.toSqlQuery() is com.kotlinorm.syntax.statement.SqlQuery.Select) {
            "query was ${item?.query?.toSqlQuery()?.let { it::class.qualifiedName }}"
        },
    )

    return failures.firstOrNull() ?: "OK"
}

inline fun expect(condition: Boolean, message: () -> String): String? {
    return if (condition) null else "Fail: ${message()}"
}
