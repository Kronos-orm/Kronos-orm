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

// Verifies per-element property evaluation and a captured bound in a nested iterable predicate.

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("element_row")
data class ElementRow(val id: Int = 0, val label: String = "") : KPojo

private class Element(private val text: String) {
    var reads = 0
    val term: String get() {
        reads++
        return text
    }
}

/**
 * Expand two captured elements into separate OR branches. Validate both predicates
 * and then check that building them read each captured getter exactly once.
 */
fun box(): String {
    val values = listOf(Element("east"), Element("west"))
    val minimum = 5
    val query = ElementRow().select { it.id }.where { row ->
        values.any { item -> row.label.contains(item.term) && row.id > minimum }
    }.toSqlQuery() as SqlQuery.Select
    val result = query.where as? SqlExpr.Binary ?: return "Fail: missing predicate in $query"
    if (result.operator != SqlBinaryOperator.Or) return "Fail: unexpected root $result"
    // Validate both sides to catch accidental reuse of only the first mapped expression.
    for (arm in listOf(result.left, result.right)) {
        verifyArm(arm)?.let { return it }
    }
    if (values.any { it.reads != 1 }) return "Fail: getter reads were ${values.map { it.reads }}"
    return "OK"
}

/** Each OR arm must combine the element-specific match with the same captured lower bound. */
private fun verifyArm(arm: SqlExpr): String? {
    if (arm !is SqlExpr.Binary || arm.operator != SqlBinaryOperator.And) return "Fail: arm was $arm"
    if (arm.left !is SqlExpr.Like) return "Fail: match was ${arm.left}"
    if ((arm.right as? SqlExpr.Binary)?.operator != SqlBinaryOperator.GreaterThan) return "Fail: bound was ${arm.right}"
    return null
}
