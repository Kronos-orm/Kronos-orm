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

// Verifies nested INSERT SELECT mappings preserve property references, captured calls and subquery identity.

import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.beans.dsl.KTableForInsertSelect
import com.kotlinorm.beans.dsl.KronosFunctionExpr
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.database.SqlManager
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr

data class SourceRow(@PrimaryKey var id: Int? = null, var count: Int? = null) : KPojo

private fun SourceRow.collectValues(block: KTableForInsertSelect<SourceRow>.(SourceRow) -> Any?): List<Any?> {
    val scope = KTableForInsertSelect<SourceRow>()
    scope.block(this)
    return scope.values
}

/** Verify column identity, nested value order and single evaluation of captured Kotlin calls. */
@Suppress("CAST_NEVER_SUCCEEDS")
fun box(): String {
    val row = SourceRow()
    val query = row.select { it.id }.take(1)
    var calls = 0
    fun next(): Int = ++calls
    fun arrayOf(value: Int): Int = value + 100
    val values = row.collectValues {
        listOf(it::id, listOf(SourceRow::count, next()), query as Int?, arrayOf(1))
    }
    verifyFlatValues(values, query, calls)?.let { return it }
    // Nested brackets retain row boundaries. Evaluate each captured call once in source order.
    val scope = KTableForInsertSelect<SourceRow>()
    val mapping: KTableForInsertSelect<SourceRow>.(SourceRow) -> Any? = {
        [[it.id, next()], [it.id + 1, next()]]
    }
    scope.mapping(row)
    val rows = scope.rows
    return verifyMatrix(rows, calls)
}

/** Check field references and captured call identity before subsequent rows increment the same counter. */
private fun verifyFlatValues(values: List<Any?>, query: Any, calls: Int): String? {
    if (values.size != 5) return "Fail: values were $values"
    val columns = listOf(SqlExpr.Column("SourceRow", "id"), SqlExpr.Column("SourceRow", "count"))
    if (values.take(2) != columns) return "Fail: fields were $values"
    if (calls != 1) return "Fail: calls were $calls, values were $values"
    if (values[3] !== query) return "Fail: lost query, got ${values[3]}"
    // A local function named arrayOf is evaluated as a value, even though the standard factory is expanded.
    val actual = bindCapturedValues(values[2], values[4])
    if (actual != listOf(1, 101)) return "Fail: captured calls bound $actual"
    return null
}

/** Check matrix dimensions, SQL operands and the exact order of captured calls across both rows. */
private fun verifyMatrix(rows: List<List<Any?>>, calls: Int): String {
    if (rows.map { it.size } != listOf(2, 2)) return "Fail: bad row boundaries $rows"
    if (rows[0][0] != SqlExpr.Column("SourceRow", "id")) return "Fail: bad id column $rows"
    val addition = (rows[1][0] as? KronosFunctionExpr)?.expr as? SqlExpr.Binary
    if (addition?.operator != SqlBinaryOperator.Plus || (addition.left as? SqlExpr.Column)?.columnName != "id" ||
        addition.right != SqlExpr.NumberLiteral("1")) return "Fail: expected id + 1, saw $addition"
    val bound = bindCapturedValues(rows[0][1], rows[1][1])
    if (calls != 3 || bound != listOf(2, 3)) return "Fail: calls $calls bound $bound"
    return "OK"
}

/**
 * Replay only the captured cells through the public INSERT planner. The source callback
 * already ran, so inspecting its bindings must never call next() or the local arrayOf again.
 */
private fun bindCapturedValues(first: Any?, second: Any?): List<Any?> {
    val replay: (KTableForInsertSelect<SourceRow>, SourceRow) -> Any? = { scope, _ ->
        scope.addValue(first)
        scope.addValue(second)
        null
    }
    val wrapper = CompilerTestDataSourceWrapper
    val parameters = linkedMapOf<String, Any?>()
    val slots = SqlSlotBindings()
    val statement = SourceRow().select().insert<SourceRow>(replay).toSqlStatement(parameters, wrapper, slots)
    val rendered = SqlManager.renderStatement(wrapper, statement, parameters, slotBindings = slots)
    check(rendered.slotOccurrences.size == 2)
    return rendered.orderedParameters
}
