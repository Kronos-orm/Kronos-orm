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
    verifyAliasedRightJoin()
    verifyLocalJoinLabels()
    verifyFullJoinAliases()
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

/**
 * A right join extends the root only, even if the select lambda calls the root
 * by another name. Literal labels are available during the initial type refinement.
 */
private fun verifyAliasedRightJoin() {
    val query = Receipt().join(Shipment()) { receipt, shipment ->
        val joined = rightJoin { receipt.id == shipment.receipt }
        val source = joined
        source.select { root -> [root.code.alias("receiptNumber"), shipment.code to "shippingCode"] }
    }
    check(inferred { query.toList().first().receiptNumber } == typeOf<Int?>())
    check(inferred { query.toList().first().shippingCode } == typeOf<String>())
    val statement = query.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    check(statement.select.map { (it as SqlSelectItem.Expr).alias } == listOf("receiptNumber", "shippingCode"))
}

/** Local immutable labels resolve at SQL lowering time for both alias forms. */
private fun verifyLocalJoinLabels() {
    val numeric = "receiptNumber"
    val text = "shippingCode"
    val query = Receipt().join(Shipment()) { receipt, shipment ->
        rightJoin { receipt.id == shipment.receipt }.select { root ->
            [root.code.alias(numeric), shipment.code to text]
        }
    }
    val statement = query.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    check(statement.select.map { (it as SqlSelectItem.Expr).alias } == listOf(numeric, text))
}

/**
 * A full join extends both sources. Re-select each label under a new name, preserving
 * the joined property's type when the derived source exposes only generated columns.
 */
private fun verifyFullJoinAliases() {
    val joined = Receipt().join(Shipment()) { receipt, shipment ->
        fullJoin { receipt.id == shipment.receipt }.select {
            [receipt.code.alias("codeNumber"), shipment.code.alias("codeLabel")]
        }
    }
    val derived = joined.select { [it.codeLabel to "textCode", it.codeNumber to "numericCode"] }
    check(inferred { derived.toList().first().textCode } == typeOf<String?>())
    check(inferred { derived.toList().first().numericCode } == typeOf<Int?>())
    val statement = derived.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    val columns = statement.select.map { (it as SqlSelectItem.Expr).expr as SqlExpr.Column }
    check(columns.map { it.columnName } == listOf("codeLabel", "codeNumber"))
}
