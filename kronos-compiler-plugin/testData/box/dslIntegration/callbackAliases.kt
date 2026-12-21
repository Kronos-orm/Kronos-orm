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
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect

data class CallbackRow(var id: Int = 2, var name: String = "row") : KPojo

private fun collect(row: CallbackRow, fields: ToSelect<CallbackRow, Any?>): List<String> {
    val table = KTableForSelect<CallbackRow>()
    fields!!(table, row)
    return table.fields.map { it.name }
}

private fun bindings(row: CallbackRow, predicate: ToFilter<CallbackRow, Boolean?>): Map<String, Any?> {
    val scope = KTableForCondition<CallbackRow>()
    check(predicate(scope, row) == false)
    return scope.parameterValues.toMap()
}

/**
 * Reuse the same row and captured counter across selection, filter and nested callbacks.
 * Every invocation must increment it once, even on a labeled return from an inline scope.
 */
fun box(): String {
    var effects = 0
    val row = CallbackRow()
    verifySelections(row) { effects++ }?.let { return it }
    if (effects != 3) return "prefix ran $effects times"

    // The same predicate alias must follow both the early and fallthrough paths.
    var early = true
    val predicate: ToFilter<CallbackRow, Boolean?> = checkRow@{ current ->
        current.id > 1
        run {
            effects++
            if (!early) return@run
            return@checkRow current.name == "early"
        }
        current.name == "late"
    }
    verifyPredicate(row, predicate) { early = false }?.let { return it }

    val nested: ToSelect<CallbackRow, Any?> = fields@{ current ->
        with(current) {
            run {
                effects++
                if (early) return@fields [current.id, current.name]
            }
        }
        current.name
    }
    if (collect(row, nested) != listOf("name")) return "nested fallthrough"
    early = true
    if (collect(row, nested) != listOf("id", "name")) return "nested selection"
    if (effects != 7) return "nested scopes ran ${effects - 3} times"
    verifyStandalone(row)?.let { return it }
    verifyConditional(row, early) { effects++ }?.let { return it }
    if (effects != 8) return "conditional alias executed more than once"
    return "OK"
}

/**
 * Compare a named alias with its source lambda and a direct trailing lambda.
 * Forward each side effect to the shared counter used by the later filter tests.
 */
private fun verifySelections(row: CallbackRow, record: () -> Unit): String? {
    val selection: ToSelect<CallbackRow, Any?> = {
        record()
        [it.name, it.id]
    }
    // Reusing the same callback must not append fields from its previous execution.
    val alias = selection
    val expected = listOf("name", "id")
    if (collect(row, fields = alias) != expected) return "aliased selection"
    if (collect(row, selection) != expected) return "reused selection"
    if (collect(row) { record(); it.id } != listOf("id")) return "direct selection"
    return null
}

/**
 * Calling a filter alias directly must record both predicate statements, even when
 * the compiler cannot discover the callback through an ORM function argument.
 */
private fun verifyStandalone(row: CallbackRow): String? {
    // Neither the declaration nor its alias is an argument to an ORM function.
    val local: ToFilter<CallbackRow, Boolean?> = {
        it.id > 4
        it.name == "direct"
    }
    val standalone = KTableForCondition<CallbackRow>()
    val invokeAlias = local
    invokeAlias(standalone, row)
    if (standalone.parameterValues != mapOf("idMin" to 4, "name" to "direct")) {
        return "standalone invocation lost a condition: ${standalone.parameterValues}"
    }
    return null
}

/** Selecting between callbacks must preserve the chosen field and run only its side effects. */
private fun verifyConditional(row: CallbackRow, early: Boolean, record: () -> Unit): String? {
    val conditional: ToSelect<CallbackRow, Any?> = if (early) {
        { record(); it.name }
    } else {
        { record(); it.id }
    }
    if (collect(row, conditional) != listOf("name")) return "conditional callback selection"
    return null
}

/** Execute the alias before changing the captured branch flag and invoking the source predicate. */
private fun verifyPredicate(
    row: CallbackRow,
    predicate: ToFilter<CallbackRow, Boolean?>,
    useFallthrough: () -> Unit
): String? {
    val shared = predicate
    if (bindings(row, predicate = shared) != mapOf("idMin" to 1, "name" to "early")) return "early predicate"
    useFallthrough()
    if (bindings(row, predicate) != mapOf("idMin" to 1, "name" to "late")) return "late predicate"
    return null
}
