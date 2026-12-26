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

// Verifies single and paired physical selectors use live column names and keep repeated argument labels.

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem

@Table("physical_source")
data class PhysicalSource(
    var id: Int = 0,
    var label: String = "",
    @Column("source_tag") var tag: String = ""
) : KPojo

data class KeyPair(val first: Int, val second: Int)
data class TripleCard(val first: String, val second: Int, val third: String)

private fun SqlQuery.outputs() = (this as SqlQuery.Select).select.map {
    val item = it as SqlSelectItem.Expr
    (item.expr as SqlExpr.Column).columnName to item.metadata?.outputName
}

private fun aliases(source: PhysicalSource) =
    source.select { [it.label.alias("title"), it.id] }.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select

private fun repeated(source: PhysicalSource) =
    source.select { KeyPair(it.id, it.id) }.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select

/** A cached SQL string alone cannot prove that the pair bypassed both column cache lookups. */
private fun staticItems(): List<SqlSelectItem.Expr> {
    val owner = PhysicalSource::class.java
    val holder = Class.forName("\$KronosSql\$PhysicalSource", true, owner.classLoader)
    return holder.declaredFields.filter { it.type == SqlSelectItem.Expr::class.java }.map {
        it.isAccessible = true
        it.get(null) as SqlSelectItem.Expr
    }
}

/**
 * Both columns must come from static syntax while their physical names match.
 * Changing one descriptor must rebind only that occurrence, preserving the first
 * output's label and leaving the original nodes intact for the next row.
 */
private fun verifyPhysicalItems() {
    val source = PhysicalSource()
    val aliasQuery = aliases(source)
    val dto = repeated(source)
    val wide = source.select { TripleCard(it.tag, it.id, it.label) }
        .toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    val candidates = staticItems()
    for (item in aliasQuery.select + dto.select + wide.select) check(candidates.any { it === item })
    check(wide.outputs().map { it.first } == listOf("source_tag", "id", "label"))
    check(aliasQuery.outputs() == listOf("label" to "title", "id" to "id"))
    check(dto.outputs() == listOf("id" to "__kronos_arg_1", "id" to "__kronos_arg_2"))
    check(dto.select[0] !== dto.select[1])

    val field = source.__columns.first { it.name == "id" }
    field.columnName = "other_key"
    val routed = aliases(source)
    check(routed.select[0] === aliasQuery.select[0])
    check(routed.outputs() == listOf("label" to "title", "other_key" to "id"))
    check(aliasQuery.outputs().last() == ("id" to "id"))
    field.columnName = "id"
    check(aliases(source).select[1] === aliasQuery.select[1])
}

fun box(): String {
    val db = CompilerTestDataSourceWrapper
    verifyPhysicalItems()
    for (column in listOf("key_one", "key_two")) {
        val source = PhysicalSource()
        source.__columns.first { it.name == "id" }.columnName = column
        val one = source.select { it.id }.toSqlQuery(db).outputs()
        if (one != listOf(column to "id")) return "Fail: single field was $one"
        val pair = aliases(source).outputs()
        if (pair != listOf("label" to "title", column to "id")) return "Fail: pair was $pair"
        val duplicate = repeated(source).outputs()
        if (duplicate != listOf(column to "__kronos_arg_1", column to "__kronos_arg_2")) {
            return "Fail: repeated arguments were $duplicate"
        }
    }
    return "OK"
}
