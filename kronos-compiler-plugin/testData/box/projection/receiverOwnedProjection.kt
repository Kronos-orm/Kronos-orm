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

import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import kotlin.reflect.typeOf

@Table("receipt")
data class Receipt(val id: Int = 0, val code: Int = 0, val revision: Int = 0) : KPojo

@Table("shipment")
data class Shipment(val receipt: Int = 0, val code: String = "") : KPojo

/** The receiver of each code property determines the generated type even when both names are identical. */
fun box(): String {
    verifyJoinedOwners()
    verifyExplicitReceiver()
    return "OK"
}

/**
 * Both tables have a code. Preserve the numeric type on the root and infer a nullable
 * String for the outer-joined source. Verify the actual SQL still uses distinct tables.
 */
private fun verifyJoinedOwners() {
    val joined = Receipt().join(Shipment()) { receipt, shipment ->
        leftJoin { receipt.id == shipment.receipt }.select {
            [receipt.code to "receiptCode", shipment.code to "shipmentCode"]
        }
    }
    // Compile against the generated row without running an external database query.
    check(inferred { joined.toList().first().receiptCode } == typeOf<Int>())
    check(inferred { joined.toList().first().shipmentCode } == typeOf<String?>())
    val query = joined.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    val columns = query.select.map { (it as SqlSelectItem.Expr).expr as SqlExpr.Column }
    check(columns.map { it.columnName } == listOf("code", "code")) { columns }
    check(columns.first().tableName != columns.last().tableName) { columns }
}

private inline fun <reified T> inferred(@Suppress("UNUSED_PARAMETER") read: () -> T) = typeOf<T>()

/**
 * Exclude a property by named argument and another by class reference. Restore one
 * through an explicitly labelled outer receiver, independently of the inner row name.
 */
private fun verifyExplicitReceiver() {
    val result = Receipt().run original@{
        select { row ->
            [row.minus(other = row.code) - Receipt::revision, this@original.code to "previousCode"]
        }
    }
    // Both an exclusion-only context and a lost outer receiver would change this field list.
    val query = result.toSqlQuery() as SqlQuery.Select
    val names = query.select.map { item ->
        val expression = item as SqlSelectItem.Expr
        expression.metadata?.outputName ?: expression.alias
    }
    check(names == listOf("id", "previousCode")) { names }
}
