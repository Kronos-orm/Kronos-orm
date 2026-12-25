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

import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect

data class CallbackControlRow(var id: Int = 2, var name: String = "row") : KPojo

private fun columns(fields: ToSelect<CallbackControlRow, Any?>): List<String> {
    val table = KTableForSelect<CallbackControlRow>()
    check(fields!!(table, CallbackControlRow()) == null)
    return table.fields.map { it.name }
}

private fun parameters(predicate: ToFilter<CallbackControlRow, Boolean?>): Map<String, Any?> {
    val table = KTableForCondition<CallbackControlRow>()
    predicate(table, CallbackControlRow())
    check((table.sqlExpr as? SqlExpr.Binary)?.operator == SqlBinaryOperator.And) { table.sqlExpr.toString() }
    return table.parameterValues.toMap()
}

fun box(): String {
    val trace = mutableListOf<String>()
    var subjects = 0
    for (mode in 0..2) {
        val selected = columns(fields = select@{
            if (mode == 0) return@select it.id
            try {
                if (mode == 1) {
                    trace += "name"
                    it.name
                } else {
                    error("use fallback")
                }
            } catch (_: IllegalStateException) {
                trace += "both"
                [it.id, it.name]
            } finally {
                trace += "finally"
            }
        })
        val expected = listOf(listOf("id"), listOf("name"), listOf("id", "name"))[mode]
        if (selected != expected) return "mode $mode returned $selected"

        val values = parameters(predicate = where@{
            it.id > 1
            if (mode == 0) return@where it.name == "early"
            when (mode.also { subjects++ }) {
                1 -> it.name == "one"
                else -> it.name == "two"
            }
        })
        val name = listOf("early", "one", "two")[mode]
        if (values != mapOf("idMin" to 1, "name" to name)) return "mode $mode bound $values"
    }
    if (subjects != 2) return "subject evaluated $subjects times"
    if (trace != listOf("name", "finally", "both", "finally")) return "trace $trace"
    return "OK"
}
