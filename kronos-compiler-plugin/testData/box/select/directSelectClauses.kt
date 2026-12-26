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

// Direct selection clauses retain receiver identity, changing columns, ordering and callback effects.

import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.ConstructorSelectClause
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.types.ToSort
import kotlin.reflect.typeOf

@Table("direct_select")
data class DirectRow(var id: Int = 0, var rank: Int = 0) : KPojo

data class DirectDto(val id: Int)

private fun SqlQuery.order(): Pair<String, SqlOrdering?> {
    val item = (this as SqlQuery.Select).orderBy.single()
    return (item.expr as SqlExpr.Column).columnName to item.ordering
}

private fun selectRange(row: DirectRow, start: Int): SelectClause<DirectRow, DirectRow, DirectRow> {
    val end = start + 4
    return row.select().where { it.id >= start && it.id < end }.orderByDesc { it.rank }
}

private fun dto(row: DirectRow, key: Int): ConstructorSelectClause<DirectRow, DirectDto> =
    row.select { DirectDto(it.id) }.where { it.id == key }.orderByDesc { it.rank.asc() }

/** Exercise the generated projection, two stable operands and the typed terminal together. */
private fun checkScalarChain(row: DirectRow, start: Int, name: String): String? {
    val end = start + 7
    var observed: KAtomicQueryTask? = null
    val db = object : KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
        override fun toList(task: KAtomicQueryTask): List<Any?> {
            observed = task
            return listOf(start)
        }
    }
    val values = row.select { it.rank }.where { it.id >= start && it.id < end }
        .orderBy { it.id }.cascade(false).toList<Int>(db)
    val task = observed ?: return "Fail: missing execution"
    val query = task.statement as SqlQuery.Select
    val item = query.select.single() as SqlSelectItem.Expr
    if ((item.expr as SqlExpr.Column).columnName != name || item.metadata?.outputName != "rank" ||
        query.order() != ("id" to SqlOrdering.Asc) || task.parsed().jdbcParamList.toList() != listOf(start, end) ||
        task.targetType != typeOf<Int>() || values != listOf(start)
    ) return "Fail: scalar query was $query with ${task.paramMap}"
    return null
}

fun box(): String {
    val db = CompilerTestDataSourceWrapper
    for ((index, name) in listOf("rank_one", "rank_two", "rank_one").withIndex()) {
        val row = DirectRow()
        row.__columns.first { it.name == "rank" }.columnName = name
        checkScalarChain(row, index, name)?.let { return it }
        val task = selectRange(row, index).build(db).atomicTask
        if (task.parsed().jdbcParamList.toList() != listOf(index, index + 4) ||
            task.statement?.order() != (name to SqlOrdering.Desc)
        ) return "Fail: range or order was ${task.statement}"

        val projection = dto(row, index)
        val bound = projection.build(db).atomicTask
        if (bound.paramMap["id"] != index || projection.toSqlQuery(db).order() != (name to SqlOrdering.Asc)) {
            return "Fail: DTO order or predicate was ${bound.statement} with ${bound.paramMap}"
        }
    }

    val source = DirectRow()
    val minimum = 2
    val original = source.select()
    val same = original.where { it.id > minimum }.orderBy { it.rank.desc() }
    if (same !== original || same.toSqlQuery(db).order() != ("rank" to SqlOrdering.Desc)) {
        return "Fail: original query or explicit direction changed"
    }

    var effects = ""
    val stored: ToSort<DirectRow, Any?> = { effects += "S"; it.id }
    val dynamic = source.select()
        .where { effects += "W"; it.id == minimum }
        .orderByDesc(stored)
        .orderBy { effects += "O"; it.rank }
    if (effects != "WSO" || dynamic.toSqlQuery(db).order() != ("rank" to SqlOrdering.Asc)) {
        return "Fail: callback order or replacement was $effects"
    }

    effects = ""
    val effectful = source.select {
        effects += "P"
        it.rank
    }.where {
        effects += "W"
        it.id == minimum
    }
    effectful.toSqlQuery(db)
    if (effects != "PW") return "Fail: projection evaluation was $effects"

    val selected = source.select { it.id }.where { it.id == minimum }.orderByDesc { it.rank }
    if (selected.toSqlQuery(db).order() != ("rank" to SqlOrdering.Desc)) return "Fail: generated context"
    return "OK"
}
