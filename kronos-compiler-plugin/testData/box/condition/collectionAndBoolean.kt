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

// Verifies collection membership and boolean composition lower to syntax SqlExpr conditions.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForCondition.Companion.afterFilter
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.types.ToFilter

@Table(name = "tb_condition_group_user")
data class ConditionGroupUser(
    var id: Int? = null,
    var name: String? = null,
    var age: Int? = null,
) : KPojo

data class CapturedGroupCondition(
    val expr: SqlExpr?,
    val parameters: Map<String, Any?>
)

fun groupWhere(user: ConditionGroupUser, block: ToFilter<ConditionGroupUser, Boolean?>): CapturedGroupCondition {
    var result: CapturedGroupCondition? = null
    user.afterFilter {
        sourceValues = user.toDataMap()
        block(it)
        result = CapturedGroupCondition(sqlExpr, parameterValues.toMap())
    }
    return result ?: CapturedGroupCondition(null, emptyMap())
}

/** Run the predicate checks in order and report the first failing SQL shape or binding. */
fun box(): String {
    Kronos.naming.column = Naming.LINE_HUMP
    Kronos.naming.table = Naming.LINE_HUMP
    val user = ConditionGroupUser()
    return checkMembership(user)
        ?: checkConjunction(user)
        ?: checkNegatedMembership(user)
        ?: checkGatedDisjunction(user)
        ?: checkNestedMembership(user)
        ?: "OK"
}

/** Ensure IN keeps the entire collection in a single expandable parameter. */
private fun checkMembership(user: ConditionGroupUser): String? {
    val ids = [1, 2, 3]
    val capturedInCondition = groupWhere(user) { it.id in ids }
    val inCondition = capturedInCondition.expr as? SqlExpr.In
    val inColumn = inCondition?.expr as? SqlExpr.Column
    val inValues = (inCondition?.`in` as? SqlInRightOperand.Values)?.items
    val expected = listOf(SqlExpr.Parameter(SqlParameter.Named("idList"), expandAsList = true))
    return when {
        inColumn?.columnName != "id" -> "Fail: in field was ${inColumn?.columnName}"
        inValues != expected -> "Fail: in values were $inValues"
        capturedInCondition.parameters != mapOf("idList" to listOf(1, 2, 3)) ->
            "Fail: in parameters were ${capturedInCondition.parameters}"
        else -> null
    }
}

/** Verify both children survive lowering in their original order. */
private fun checkConjunction(user: ConditionGroupUser): String? {
    val andCondition = groupWhere(user) { (it.name == "Ada") && (it.age > 18) }.expr as? SqlExpr.Binary
    if (andCondition?.operator != SqlBinaryOperator.And) return "Fail: group operator was ${andCondition?.operator}"
    val firstColumn = (andCondition.left as? SqlExpr.Binary)?.left as? SqlExpr.Column
    val secondColumn = (andCondition.right as? SqlExpr.Binary)?.left as? SqlExpr.Column
    return when {
        firstColumn?.columnName != "name" -> "Fail: first child was ${firstColumn?.columnName}"
        secondColumn?.columnName != "age" -> "Fail: second child was ${secondColumn?.columnName}"
        else -> null
    }
}

/** Negation may share the OR tree, but each execution must bind its own list. */
private fun checkNegatedMembership(user: ConditionGroupUser): String? {
    // Same site and alias, different list values and cardinality. De Morgan flips both leaves.
    val first = negatedGroup(user, listOf(7))
    val second = negatedGroup(user, listOf(8, 9))
    val group = first.expr as? SqlExpr.Binary ?: return "Fail: missing negated group"
    return when {
        !group.isNegatedMembership() -> "Fail: incorrect negated group $group"
        first.expr !== second.expr -> "Fail: grouped predicate was rebuilt"
        first.parameters["idList"] != listOf(7) || second.parameters["idList"] != listOf(8, 9) ->
            "Fail: reused a list binding"
        else -> null
    }
}

private fun negatedGroup(user: ConditionGroupUser, values: List<Int?>) =
    groupWhere(user) { !(it.id in values && it.name == null) }

private fun SqlExpr.Binary.isNegatedMembership(): Boolean =
    operator == SqlBinaryOperator.Or && (left as? SqlExpr.In)?.withNot == true

/** Check that temporarily omitting the OR does not retain stale parameters. */
private fun checkGatedDisjunction(user: ConditionGroupUser): String? {
    // Changing a Kotlin gate must skip both comparisons and their binding side effects.
    fun gated(enabled: Boolean, id: Int) = groupWhere(user) { (it.id == id || it.id == 0).takeIf(enabled) }
    val active = gated(true, 13)
    val omitted = gated(false, 14)
    val resumed = gated(true, 15)
    if ((active.expr as? SqlExpr.Binary)?.operator != SqlBinaryOperator.Or) return "Fail: gated OR ${active.expr}"
    if (omitted.expr != null || omitted.parameters.isNotEmpty()) return "Fail: ignored gate bound $omitted"
    return checkResumedDisjunction(active, resumed)
}

private fun checkResumedDisjunction(active: CapturedGroupCondition, resumed: CapturedGroupCondition): String? =
    if (active.expr !== resumed.expr || active.parameters.values.toList() != listOf(13, 0) ||
        resumed.parameters.values.toList() != listOf(15, 0)
    ) "Fail: OR tree reuse or bindings $active / $resumed" else null

/** Check JDBC binding order and placeholder count when the inner list changes width. */
private fun checkNestedMembership(user: ConditionGroupUser): String? {
    // Reuse both query shapes across different array widths and values. The nested query
    // must forward list occurrence metadata, including after another outer IN parameter.
    fun nested(ids: Array<Int?>) = user.select().where { outer ->
        outer.id in listOf(42, 43) && outer.id in ConditionGroupUser().select { it.id }.where { it.id in ids }
    }.build(CompilerTestDataSourceWrapper).atomicTask.parsed()
    for (width in listOf(100, 2, 100)) {
        val ids = Array<Int?>(width) { width + it }
        val parsed = nested(ids)
        val expected = listOf(42, 43) + ids.toList()
        if (parsed.jdbcParamList.toList() != expected) return "Fail: nested IN values ${parsed.jdbcParamList.toList()}"
        if (parsed.jdbcSql.count { it == '?' } != expected.size) return "Fail: nested IN SQL ${parsed.jdbcSql}"
    }
    return null
}
