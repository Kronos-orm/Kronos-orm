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

// Verifies the binding order of a compiled range and changing null shape at one comparison site.

import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToFilter

@Table("filter_order")
data class OrderedSource(var id: Int = 0) : KPojo

class Limits(var start: Int) {
    var reads = ""
    val low: Int get() {
        reads += "L"
        if (start < 0) error("low")
        return start
    }
    val high: Int get() {
        reads += "H"
        return start + 5
    }
}

class ReplacingKey(private val source: OrderedSource) {
    var reads = 0
    val key: Int get() {
        reads++
        val columns = source.__columns
        columns[0] = columns[0].copy(columnName = "replacement")
        return 19
    }
}

private fun SqlQuery.filterColumn(): String? {
    val binary = (this as SqlQuery.Select).where as? SqlExpr.Binary
    return (binary?.left as? SqlExpr.Column)?.columnName
}

fun box(): String {
    val db = CompilerTestDataSourceWrapper
    val limits = Limits(2)
    fun range() = OrderedSource().select().where { it.id >= limits.low && it.id < limits.high }
    for (start in listOf(2, 17)) {
        limits.start = start
        limits.reads = ""
        val task = range().build(db).atomicTask
        val args = task.parsed().jdbcParamList.toList()
        if (args != listOf(start, start + 5) || limits.reads != "LH") {
            return "Fail: range values were $args after ${limits.reads}"
        }
    }
    limits.reads = ""
    limits.start = -1
    val failure = runCatching { range() }.exceptionOrNull()
    if (failure?.message != "low" || limits.reads != "L") {
        return "Fail: exception was $failure after ${limits.reads}"
    }

    fun equality(key: Int?) = OrderedSource().where { it.id == key }
    for (key in listOf(3, null, 11)) {
        val query = equality(key)
        val comparison = (query.toSqlQuery(db) as SqlQuery.Select).where as? SqlExpr.Binary
        val operator = if (key == null) SqlBinaryOperator.Is() else SqlBinaryOperator.Equal
        val args = query.build(db).atomicTask.parsed().jdbcParamList.toList()
        if (comparison?.operator != operator || args != listOfNotNull(key)) {
            return "Fail: equality for $key was $comparison with $args"
        }
    }

    // Named comparisons resolve the Field first. A scalar slot resolves its owner
    // first and looks up the Field inside the helper after evaluating the RHS.
    val namedSource = OrderedSource()
    val namedKey = ReplacingKey(namedSource)
    val namedColumn = namedSource.select().where { it.id == namedKey.key }.toSqlQuery(db).filterColumn()
    val slotSource = OrderedSource()
    val slotKey = ReplacingKey(slotSource)
    val slotColumn = slotSource.where { it.id == slotKey.key }.toSqlQuery(db).filterColumn()
    if (namedColumn != "id" || slotColumn != "replacement" || namedKey.reads != 1 || slotKey.reads != 1) {
        return "Fail: named $namedColumn (${namedKey.reads}), slot $slotColumn (${slotKey.reads})"
    }

    // A second invocation must update the maps already observed by the callback.
    val scope = KTableForCondition<OrderedSource>()
    val row = OrderedSource()
    val predicate: ToFilter<OrderedSource, Boolean?> = { it.id == limits.low }
    limits.start = 9
    predicate(scope, row)
    val fields = scope.parameterFields
    val values = scope.parameterValues
    limits.start = 13
    predicate(scope, row)
    if (scope.parameterValues !== values || scope.parameterFields !== fields ||
        values != mapOf("id" to 9, "id@1" to 13) || fields.keys.toList() != values.keys.toList()
    ) return "Fail: exposed maps were $values and $fields"
    return "OK"
}
