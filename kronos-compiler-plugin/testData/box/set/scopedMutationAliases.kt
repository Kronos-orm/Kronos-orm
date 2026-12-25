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
import com.kotlinorm.interfaces.KPojo

data class AliasTarget(var id: Int? = null, var label: String? = null, var revision: Int? = null) : KPojo

/**
 * Verify that immutable aliases and scope-function receivers still identify the target row.
 * An object of the same class that is outside that binding keeps its ordinary Kotlin setter.
 */
fun box(): String {
    val row = AliasTarget()
    val other = AliasTarget()
    var names = emptyList<String>()
    var decrement: Number? = null
    var calls = 0
    fun next(): Int = ++calls
    row.afterSet { target ->
        val alias = target
        alias.id = next()
        alias.apply { label = "first" }
        with(alias) { revision += next() }
        // This receiver has the same type as alias but does not bind to target.
        other.apply { label = "outside" }
        target.also { selected -> selected.label = "last" }
        target::revision -= 5
        decrement = minusAssignFields.singleOrNull()?.second
        names = fields.map { it.name }
    }
    if (names != listOf("id", "label", "revision", "label", "revision")) return "Fail: fields were $names"
    if (row.id != 1 || row.label != "last" || calls != 2) return "Fail: row was $row, calls were $calls"
    if (decrement != 5) return "Fail: decrement was $decrement"
    if (other.label != "outside") return "Fail: other was $other"
    return "OK"
}
