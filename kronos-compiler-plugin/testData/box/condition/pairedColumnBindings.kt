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

// Verifies direct comparison pairs preserve live columns, binding order and repeated callback slots.

import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToFilter

@Table("pair_source")
data class PairSource(var id: Int = 0, var rank: Int = 0) : KPojo

private fun range(source: PairSource, low: Int, count: Int) = run {
    val high = low + count
    source.select().where { it.id >= low && it.id < high }
}

private fun outside(source: PairSource, low: Int, high: Int) =
    source.select().where { it.id < low || it.rank >= high }

private fun named(source: PairSource, low: Int, high: Int) =
    source.select().where { it.id == low && it.rank == high }

private fun SqlExpr.Binary.columns(): List<String> = listOf(left, right).map {
    ((it as SqlExpr.Binary).left as SqlExpr.Column).columnName
}

private fun SqlExpr.Binary.slots(): List<SqlParameter.SlotRef> = listOf(left, right).map {
    ((it as SqlExpr.Binary).right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
}

fun box(): String {
    val db = CompilerTestDataSourceWrapper
    val row = PairSource()
    for ((index, label) in listOf("rank", "rank", "changed", "rank").withIndex()) {
        row.__columns.first { it.name == "rank" }.columnName = label
        val start = index * 10
        val end = start + 3
        val inside = range(row, start, 3).build(db).atomicTask
        val values = inside.parsed().jdbcParamList.toList()
        val root = (inside.statement as SqlQuery.Select).where as SqlExpr.Binary
        if (root.operator != SqlBinaryOperator.And || root.columns() != listOf("id", "id") ||
            values != listOf(start, end)
        ) return "Fail: range was $root with $values"

        val other = outside(row, start, end).build(db).atomicTask
        val either = (other.statement as SqlQuery.Select).where as SqlExpr.Binary
        val bound = other.parsed().jdbcParamList.toList()
        if (either.operator != SqlBinaryOperator.Or || either.columns() != listOf("id", label) ||
            bound != listOf(start, end)
        ) return "Fail: disjunction was $either with $bound"

        val pair = named(row, start, end).build(db).atomicTask
        if (pair.paramMap.keys.toList() != listOf("id", "rank") ||
            pair.parsed().jdbcParamList.toList() != listOf(start, end)
        ) return "Fail: named pair was ${pair.paramMap}"
    }

    val scope = KTableForCondition<PairSource>()
    val low = 1
    val high = 2
    val changing = PairSource()
    val delegated by lazy {
        changing.__columns.first { it.name == "id" }.columnName = "after_read"
        high
    }
    val dynamic = changing.select().where { it.id >= low && it.id < delegated }.toSqlQuery(db) as SqlQuery.Select
    val changed = (dynamic.where as? SqlExpr.Binary)?.columns()
    if (changed != listOf("id", "after_read")) return "Fail: delegated value changed columns to $changed"

    val repeated: ToFilter<PairSource, Boolean?> = { it.id > low && it.id <= high }
    repeated(scope, row)
    repeated(scope, row)
    val both = scope.sqlExpr as? SqlExpr.Binary ?: return "Fail: repeated pair was ${scope.sqlExpr}"
    val first = (both.left as SqlExpr.Binary).slots()
    val second = (both.right as SqlExpr.Binary).slots()
    if (first.map { it.slotId } != listOf(0, 0) || second != first.map { it.copy(slotId = 1) }) {
        return "Fail: repeated slots were $first and $second"
    }

    val names = KTableForCondition<PairSource>()
    val id = row.__columns.first { it.name == "id" }
    val rank = row.__columns.first { it.name == "rank" }
    names.bindParameter(id, null, "id")
    names.bindParameter(rank, 14, "rank")
    names.bindParameter(id, 19, "id")
    if (names.parameterValues.toList() != listOf("id" to null, "rank" to 14, "id@1" to 19) ||
        names.parameterFields.values.toList() != listOf(id, rank, id)
    ) return "Fail: expanded names were ${names.parameterValues}"
    return "OK"
}
