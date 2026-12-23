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

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem

data class TerminalAccount(val id: Int = 0) : KPojo
data class TerminalEvent(val accountId: Int = 0, val sequence: Int = 0, val title: String = "") : KPojo

/**
 * Find the second most recent event for each account. The scalar terminal supplies a
 * row limit to the inner query, while the outer query retains its independent pagination.
 */
fun box(): String {
    val accounts = TerminalAccount().select { account ->
        [
            account.id,
            TerminalEvent().select { it.title }
                .where { it.accountId == account.id }
                .orderByDesc { it.sequence }
                .skip(1)
                .firstOrNull() to "previousTitle"
        ]
    }.take(9)
    // Build the plan without a data source. Eager execution inside the projection would fail here.
    val outer = accounts.toSqlQuery() as SqlQuery.Select
    check((outer.limit?.fetch?.limit as SqlExpr.NumberLiteral).number == "9")
    check(outer.orderBy.isEmpty())
    val previous = outer.select.last() as SqlSelectItem.Expr
    check(previous.metadata?.outputName == "previousTitle")
    val inner = (previous.expr as SqlExpr.Subquery).query as SqlQuery.Select
    verifySecondEvent(inner)
    return "OK"
}

/** Sorting, correlation and the offset must survive inside the same SELECT as the one-row bound. */
private fun verifySecondEvent(query: SqlQuery.Select) {
    check(query.where != null)
    check(query.orderBy.single().ordering == SqlOrdering.Desc)
    check((query.orderBy.single().expr as SqlExpr.Column).columnName == "sequence")
    check((query.limit?.offset as SqlExpr.NumberLiteral).number == "1")
    check((query.limit?.fetch?.limit as SqlExpr.NumberLiteral).number == "1")
}
