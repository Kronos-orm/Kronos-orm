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

import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.database.SqlManager
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.filter

private object MutationDialect : KronosDataSourceWrapper by NoneDataSourceWrapper {
    override val dbType = DBType.Postgres
    override val sqlDialect get() = SqlManager.dialectOf(dbType)
}

data class MutationRow(var id: Int = 7, var label: String = "old", var count: Int? = 1) : KPojo

/**
 * Exercise the control flow around each recorded write. Set callbacks still run Kotlin setters
 * and follow ordinary loop jumps. Update callbacks evaluate captured gates in Kotlin and lower
 * column-dependent values on the assignment right-hand side to SQL.
 */
fun box(): String {
    val row = MutationRow()
    val calls = mutableListOf<Int>()
    fun value(i: Int): String {
        calls += i
        return "label-$i"
    }
    verifyRecordedWrites(row, calls, ::value)?.let { return it }

    // A captured flag chooses the write. The database evaluates the condition on the column.
    val enabled = calls.size == 2
    val (sql, params) = row.filter { it.id == 7 }.update { target ->
        if (enabled) {
            target.label = if (target.id > 1) "active" else "inactive"
        } else {
            target.label = value(5)
        }
    }.build(MutationDialect)
    if ("CASE WHEN" !in sql || 7 !in params.values) return "Fail: SQL was $sql, params were $params"
    if (calls.size != 2 || row.label != "label-2") return "Fail: update ran setters, calls were $calls, row was $row"
    return "OK"
}

/**
 * Inspect the original row and write recorder after running nested loops. The label
 * factory updates the caller's call log so the subsequent update tests the same state.
 * A continue, a break or an untaken branch must never enqueue an assignment.
 */
private fun verifyRecordedWrites(row: MutationRow, calls: List<Int>, value: (Int) -> String): String? {
    var names = emptyList<String>()
    var increments = emptyList<Number>()
    row.afterSet { target ->
        // The writes behind continue and break must never reach the set recorder.
        for (i in 0..4) {
            if (i == 0) continue
            when (i) {
                1 -> target.label = value(i)
                2 -> listOf(3, 4).forEach { target.count += it }
                3 -> break
                else -> target.label = value(i)
            }
        }
        var index = 0
        while (index < 2) {
            index++
            if (index == 2) run { target.label = value(index) }
        }
        names = fields.map { it.name }
        increments = plusAssignFields.map { it.second }
    }
    return verifyWriteOrder(row, calls, names, increments)
}

/** The visited labels and both increments must match the exact iteration order. */
private fun verifyWriteOrder(
    row: MutationRow,
    calls: List<Int>,
    names: List<String>,
    increments: List<Number>
): String? {
    if (calls != listOf(1, 2) || row.label != "label-2") return "Fail: calls were $calls, row was $row"
    if (names != listOf("label", "count", "count", "label")) return "Fail: fields were $names"
    if (increments != listOf(3, 4)) return "Fail: increments were $increments"
    return null
}
