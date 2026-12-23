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

// Verifies guarded when branches preserve the subject and an explicit null arm skips the predicate.

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("guard_row")
data class GuardRow(val id: Int = 0) : KPojo

private fun condition(input: Any): SqlExpr? {
    val query = GuardRow().select { it.id }.where {
        when (input) {
            is Int if input > 0 -> it.id > input
            is Int -> it.id == 0
            else -> null
        }
    }.toSqlQuery() as SqlQuery.Select
    return query.where
}

fun box(): String {
    val positive = condition(4)
    if ((positive as? SqlExpr.Binary)?.operator != SqlBinaryOperator.GreaterThan) return "Fail: positive was $positive"
    val zero = condition(0)
    if ((zero as? SqlExpr.Binary)?.operator != SqlBinaryOperator.Equal) return "Fail: zero was $zero"
    val other = condition("skip")
    if (other != null) return "Fail: null arm was $other"
    return "OK"
}
