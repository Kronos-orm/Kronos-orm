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

// The compiler publishes syntax by site and keeps mutable values and field metadata on the query.

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import java.lang.reflect.Modifier

@Table("static_sale")
data class StaticSale(@Column("sale_id") var id: Int = 0, var label: String = "") : KPojo

private val db = CompilerTestDataSourceWrapper

private fun range(row: StaticSale, start: Int) = run {
    val end = start + 5
    row.select { it.label }.where { it.id >= start && it.id < end }
        .orderByDesc { it.id }.cascade(false).build(db).atomicTask
}

private fun byId(key: Int) = StaticSale().select().where { it.id == key }.build(db).atomicTask

private fun above(key: Int) = StaticSale().select().where { it.id > key }.build(db).atomicTask

// These look like direct comparisons after DSL rewriting, but reading their RHS can observe
// a mutation or run user code. None may create an extra static Equal node in this file.
private fun checkDynamicCaptures() {
    var key = 17
    val first = StaticSale().select().where { it.id == key }.build(db).atomicTask
    var reads = 0
    val delegated by lazy {
        reads++
        key
    }
    key = 19
    val second = StaticSale().select().where { it.id == delegated }.build(db).atomicTask
    check(first.parsed().jdbcParamList.toList() == listOf(17))
    check(second.parsed().jdbcParamList.toList() == listOf(19) && reads == 1)
}

// A nested inline lambda still cannot reference a file-private field from a public inline body.
inline fun <reified T> readInline(value: String): String = run {
    StaticSale().select().where { it.label == value }.build(CompilerTestDataSourceWrapper).atomicTask.sql
}

private fun staticNodes(): List<Any> {
    val holder = Class.forName("\$KronosSql\$StaticSale", true, StaticSale::class.java.classLoader)
    return holder.declaredFields.filter { it.name.startsWith("site") }.map { field ->
        check(Modifier.isStatic(field.modifiers) && Modifier.isFinal(field.modifiers) && Modifier.isPrivate(field.modifiers))
        field.isAccessible = true
        val node = field.get(null)
        check(node === field.get(null))
        node
    }
}

fun box(): String {
    val first = range(StaticSale(), 3)
    val second = range(StaticSale(), 11)
    if (first.parsed().jdbcParamList.toList() != listOf(3, 8) ||
        second.parsed().jdbcParamList.toList() != listOf(11, 16)
    ) return "Fail: values escaped into static syntax"

    checkDynamicCaptures()
    val nodes = staticNodes()
    val predicate = nodes.filterIsInstance<SqlExpr.Binary>().single { it.operator == SqlBinaryOperator.And }
    val left = predicate.left as SqlExpr.Binary
    val right = predicate.right as SqlExpr.Binary
    val column = left.left as SqlExpr.Column
    if (column.tableName != "static_sale" || column.columnName != "sale_id") return "Fail: $column"
    val low = (left.right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
    val high = (right.right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
    if (low == high || low.slotId != 0 || high.slotId != 0) return "Fail: $low and $high"
    val original = first.statement as SqlQuery.Select
    if (original.where !== predicate || (second.statement as SqlQuery.Select).where !== predicate) {
        return "Fail: unchanged range was rebuilt"
    }
    if (nodes.filterIsInstance<SqlOrderingItem>().single().ordering != SqlOrdering.Desc ||
        nodes.none { it == original.select.single() }
    ) return "Fail: missing static projection or order"

    val named = nodes.filterIsInstance<SqlExpr.Binary>().single { it.operator == SqlBinaryOperator.Equal }
    if ((named.right as SqlExpr.Parameter).parameter != SqlParameter.Named("id") ||
        byId(29).paramMap["id"] != 29 || readInline<Unit>("new").isBlank()
    ) return "Fail: named bindings"
    val scalar = nodes.filterIsInstance<SqlExpr.Binary>().single { it.operator == SqlBinaryOperator.GreaterThan }
    if ((scalar.right as SqlExpr.Parameter).parameter !is SqlParameter.SlotRef ||
        above(31).parsed().jdbcParamList.toList() != listOf(31)
    ) return "Fail: scalar slot"

    val changed = StaticSale()
    changed.__columns.first { it.name == "id" }.columnName = "alternate_id"
    val routed = (range(changed, 5).statement as SqlQuery.Select).where as SqlExpr.Binary
    if (((routed.left as SqlExpr.Binary).left as SqlExpr.Column).columnName != "alternate_id" ||
        column.columnName != "sale_id"
    ) return "Fail: live field changed the shared predicate"

    val aggregate = StaticSale().select { count().alias("total") }.toSqlQuery(db) as SqlQuery.Select
    val item = aggregate.select.single() as SqlSelectItem.Expr
    // A standalone aggregate owns the closed list in its static holder. Inspect
    // the internal type from this separate consumer without linking against it.
    val selection = nodes.single { it.javaClass.name == "com.kotlinorm.beans.dsl.PhysicalSelection" }
    val stored = selection.javaClass.getMethod("getItems").invoke(selection) as List<*>
    if (item.alias != "total" || (item.expr as SqlExpr.Function).args.isNotEmpty() || stored.single() !== item) {
        return "Fail: static count was $item"
    }
    return "OK"
}
