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
import com.kotlinorm.orm.select.map
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToSort

data class SortRecord(val id: Int = 0, val label: String = "", val rank: Int = 0) : KPojo

/**
 * Reuse a stored selector through an alias. The implicit ordering follows the caller,
 * explicit directions remain fixed, and only the branch taken contributes sort keys.
 */
fun box(): String {
    var short = false
    val trace = mutableListOf<Boolean>()
    val selector: ToSort<SortRecord, Any?> = choose@{ row ->
        trace += short
        if (short) return@choose row.label
        [row.rank, row.label.asc(), row.id.desc()]
    }
    // The two builders must not share a direction or a previous callback's fields.
    val stored = selector
    val asc = SortRecord().map().sortedBy(stored).toSqlQuery() as SqlQuery.Select
    val desc = SortRecord().map().sortedByDescending(selector).toSqlQuery() as SqlQuery.Select
    short = true
    val limited = SortRecord().map().sortedByDescending(stored).toSqlQuery() as SqlQuery.Select
    check(asc.orderBy.map { it.ordering } == listOf(SqlOrdering.Asc, SqlOrdering.Asc, SqlOrdering.Desc))
    check(desc.orderBy.map { it.ordering } == listOf(SqlOrdering.Desc, SqlOrdering.Asc, SqlOrdering.Desc))
    check(limited.orderBy.single().ordering == SqlOrdering.Desc)
    check(trace == listOf(false, false, true)) { trace }
    return "OK"
}
