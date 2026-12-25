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

// Verifies that a disabled branch binds nothing and De Morgan preserves negated predicate kinds.

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("filter_gate")
data class FilterGate(val id: Int = 0, val label: String = "") : KPojo

private var reads = 0
private val disabledId: Int get() = ++reads

private fun gated(disabled: Boolean): SqlExpr? {
    val ids = listOf(1, 2)
    val query = FilterGate().select { it.id }.where {
        (it.id == disabledId).takeUnless(disabled) && !(it.id in ids || it.label.startsWith("A"))
    }.toSqlQuery() as SqlQuery.Select
    return query.where
}

fun box(): String {
    reads = 0
    verifyDisabledGate()?.let { return it }
    val enabled = gated(false) as? SqlExpr.Binary ?: return "Fail: missing enabled condition"
    if (reads != 1) return "Fail: enabled getter ran $reads times"
    if ((enabled.left as? SqlExpr.Binary)?.operator != SqlBinaryOperator.Equal) return "Fail: gate was ${enabled.left}"
    return "OK"
}

/** A disabled gate must skip the getter without dropping the negated membership and prefix checks. */
private fun verifyDisabledGate(): String? {
    val predicate = gated(true) as? SqlExpr.Binary ?: return "Fail: missing negated condition"
    if (reads != 0) return "Fail: disabled getter ran $reads times"
    if (predicate.operator != SqlBinaryOperator.And) return "Fail: root was $predicate"
    if ((predicate.left as? SqlExpr.In)?.withNot != true) return "Fail: membership was ${predicate.left}"
    if ((predicate.right as? SqlExpr.Like)?.withNot != true) return "Fail: prefix was ${predicate.right}"
    return null
}
