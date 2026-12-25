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

// Verifies that a runtime when subject is evaluated once and only the selected arm reads captured values.

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("subject_row")
data class SubjectRow(val id: Int = 0) : KPojo

private var reads = 0
private fun subject(): Int {
    reads++
    return 2
}

private val unused: Int get() = error("unselected arm was evaluated")

fun box(): String {
    reads = 0
    val query = SubjectRow().select { it.id }.where {
        when (subject()) {
            1 -> it.id < unused
            2 -> it.id > 3
            else -> it.id == unused
        }
    }.toSqlQuery() as SqlQuery.Select
    if (reads != 1) return "Fail: subject evaluated $reads times"
    val condition = query.where as? SqlExpr.Binary ?: return "Fail: missing condition in $query"
    if (condition.operator != SqlBinaryOperator.GreaterThan) return "Fail: unexpected condition $condition"
    return "OK"
}
