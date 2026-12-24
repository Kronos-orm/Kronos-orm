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

// Verifies quantified selectable comparisons lower to syntax quantified comparison predicates.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.KTableForCondition.Companion.afterFilter
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlQuantifiedComparisonOperator
import com.kotlinorm.syntax.expr.SqlSubqueryQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToFilter

@Table(name = "tb_quantified_cmp_order")
data class QuantifiedCmpOrder(
    var id: Int? = null,
    var userId: Int? = null,
    var status: Int? = null,
) : KPojo

fun quantifiedCmpWhere(order: QuantifiedCmpOrder, block: ToFilter<QuantifiedCmpOrder, Boolean?>): SqlExpr? {
    var result: SqlExpr? = null
    order.afterFilter {
        sourceValues = order.toDataMap()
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

    verifyQuantifiedEquality()
    val anyCondition = quantifiedCmpWhere(QuantifiedCmpOrder(status = 3)) {
        it.status > any<Int>(
            QuantifiedCmpOrder()
                .select { order -> order.status }
                .where { order -> order.userId == 1 }
        )
    } as? SqlExpr.QuantifiedComparisonPredicate
    val allCondition = quantifiedCmpWhere(QuantifiedCmpOrder(status = 3)) {
        it.status > all<Int>(
            QuantifiedCmpOrder()
                .select { order -> order.status }
                .where { order -> order.userId == 1 }
        )
    } as? SqlExpr.QuantifiedComparisonPredicate
    // Negating equality must wrap the entire quantified predicate.
    val negation = quantifiedCmpWhere(QuantifiedCmpOrder()) {
        !(it.status == any<Int>(QuantifiedCmpOrder().select { order -> order.status }))
    } as? SqlExpr.Unary
    if (negation?.operator != com.kotlinorm.syntax.expr.SqlUnaryOperator.Not ||
        (negation.expr as? SqlExpr.QuantifiedComparisonPredicate)?.operator != SqlQuantifiedComparisonOperator.Equal
    ) return "Fail: incorrect quantified negation $negation"
    val anyColumn = anyCondition?.expr as? SqlExpr.Column
    val allColumn = allCondition?.expr as? SqlExpr.Column

    val failures = listOfNotNull(
        expect(anyColumn?.columnName == "status") { "ANY field was ${anyColumn?.columnName}" },
        expect(anyCondition?.operator == SqlQuantifiedComparisonOperator.GreaterThan) {
            "ANY operator was ${anyCondition?.operator}"
        },
        expect(anyCondition?.quantifier == SqlSubqueryQuantifier.Any) {
            "ANY quantifier was ${anyCondition?.quantifier}"
        },
        expect(anyCondition?.query is SqlQuery.Select) {
            "ANY query was ${anyCondition?.query?.let { it::class.qualifiedName }}"
        },
        expect(allColumn?.columnName == "status") { "ALL field was ${allColumn?.columnName}" },
        expect(allCondition?.operator == SqlQuantifiedComparisonOperator.GreaterThan) {
            "ALL operator was ${allCondition?.operator}"
        },
        expect(allCondition?.quantifier == SqlSubqueryQuantifier.All) {
            "ALL quantifier was ${allCondition?.quantifier}"
        },
        expect(allCondition?.query is SqlQuery.Select) {
            "ALL query was ${allCondition?.query?.let { it::class.qualifiedName }}"
        },
    )

    return failures.firstOrNull() ?: "OK"
}

inline fun expect(condition: Boolean, message: () -> String): String? {
    return if (condition) null else "Fail: ${message()}"
}

/** Normalizing a reversed ALL must preserve the quantifier and the outer NOT separately. */
private fun verifyQuantifiedEquality() {
    val user = QuantifiedCmpOrder()
    val reversed = quantifiedCmpWhere(user) { outer ->
        !(all<Int>(QuantifiedCmpOrder().select { it.status }) == outer.status)
    } as SqlExpr.Unary
    check(reversed.operator == com.kotlinorm.syntax.expr.SqlUnaryOperator.Not)
    val all = reversed.expr as SqlExpr.QuantifiedComparisonPredicate
    check(all.operator == SqlQuantifiedComparisonOperator.Equal)
    check(all.quantifier == SqlSubqueryQuantifier.All)
    check((all.expr as SqlExpr.Column).columnName == "status")

    val unequal = quantifiedCmpWhere(user) { outer ->
        outer.status != any<Int>(QuantifiedCmpOrder().select { it.status })
    } as SqlExpr.QuantifiedComparisonPredicate
    check(unequal.operator == SqlQuantifiedComparisonOperator.NotEqual)
    check(unequal.quantifier == SqlSubqueryQuantifier.Any)
    check((unequal.expr as SqlExpr.Column).columnName == "status")
}
