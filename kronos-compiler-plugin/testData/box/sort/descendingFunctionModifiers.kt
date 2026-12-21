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

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.types.ToSelect

data class RankedEntry(val id: Int = 0, val label: String = "", val score: Int = 0) : KPojo

/**
 * Verify default descending direction for both ordering APIs. A local override may
 * change one key without changing the next key or the other function's ordering.
 */
fun box(): String {
    val scope = KTableForSelect<RankedEntry>()
    val fields: ToSelect<RankedEntry, Any?> = { row ->
        [
            groupConcat(row.label).sortedByDescending(row.id.asc(), row.score).alias("labels"),
            count().filter { row.id != row.score }.over {
                sortedByDescending(row.score, row.id.asc())
            }.alias("rankedCount")
        ]
    }
    fields!!(scope, RankedEntry())
    // The aggregate owns an internal ORDER BY. The filtered count owns only its OVER order.
    val aggregate = (scope.selectItems.first() as SqlSelectItem.Expr).expr as SqlExpr.Function
    val window = (scope.selectItems.last() as SqlSelectItem.Expr).expr as SqlExpr.Window
    check(aggregate.orderBy.map { it.ordering } == listOf(SqlOrdering.Asc, SqlOrdering.Desc))
    check(window.window.orderBy.map { it.ordering } == listOf(SqlOrdering.Desc, SqlOrdering.Asc))
    val filtered = window.expr as SqlExpr.Function
    check(filtered.filter != null)
    check(filtered.orderBy.isEmpty())
    return "OK"
}
