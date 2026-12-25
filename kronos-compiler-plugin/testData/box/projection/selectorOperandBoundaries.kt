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

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.types.ToSelect

data class OperandRecord(val id: Int = 4, val name: String? = "A") : KPojo
data class ForeignRecord(val code: String = "foreign") : KPojo

private class LocalLabel(private val name: String) {
    fun alias(label: String) = name + label
}

/**
 * Invoke standalone callbacks directly so the test can observe both their Kotlin
 * result and the SQL collector. Unrecognized calls must never record a partial list.
 */
fun box(): String {
    val row = OperandRecord()
    val foreign = ForeignRecord()
    val local = LocalLabel("item")
    check(ordinary(row) { local.alias("1") } == "item1")
    check(ordinary(row) { foreign } === foreign)
    check(ordinary(row) { foreign.alias("record") } === foreign)
    // A Kotlin property reference is not a column when the bound object is not an entity.
    val word = "example"
    check(ordinary(row) { word::length } == word::length)
    verifyLetBoundaries(row)
    verifyQualifiedFields(row)
    return "OK"
}

/** Return the Kotlin result and reject any stray column or SQL expression. */
private fun ordinary(row: OperandRecord, callback: ToSelect<OperandRecord, Any?>): Any? {
    val scope = KTableForSelect<OperandRecord>()
    val result = callback!!(scope, row)
    check(scope.fields.isEmpty()) { scope.fields }
    check(scope.selectItems.isEmpty()) { scope.selectItems }
    return result
}

/**
 * A nullable let can be lowered only for one comparison involving the lambda parameter.
 * Captured calls, multi-statement bodies and repeated parameters must stay in Kotlin.
 */
private fun verifyLetBoundaries(row: OperandRecord) {
    var hits = 0
    val captured = row.name
    check(ordinary(row) { it.name?.let { name -> hits++; name == "A" } } == true)
    check(hits == 1)
    check(ordinary(row) { it.name?.let { name -> name == name } } == true)
    check(ordinary(row) { it.name?.let { _ -> captured == "A" } } == true)
    check(ordinary(row) { it.name?.let { name -> name == captured?.trim() } } == true)
    check(ordinary(row) { it.name?.let { name -> name.length } } == 1)
    check(ordinary(row) { it.name?.let { name -> name > "B" } } == false)
    // A captured receiver must not silently bind to the callback's name column.
    check(ordinary(row) { captured?.let { it == "A" } } == true)
}

/** A foreign unbound property reference needs the foreign provider, not the current row. */
private fun verifyQualifiedFields(row: OperandRecord) {
    val scope = KTableForSelect<OperandRecord>()
    val fields: ToSelect<OperandRecord, Any?> = { [OperandRecord::id, ForeignRecord::code] }
    fields!!(scope, row)
    check(scope.fields.map { it.name } == listOf("id", "code")) { scope.fields }
}
