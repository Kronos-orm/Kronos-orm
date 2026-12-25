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

import com.kotlinorm.beans.dsl.KTableForSet
import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.database.SqlManager
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.upsert.upsert

private object WriteDialect : KronosDataSourceWrapper by NoneDataSourceWrapper {
    override val dbType = DBType.Postgres
    override val sqlDialect get() = SqlManager.dialectOf(dbType)
}

data class ImmutableCounter(val id: Int = 7, val score: Int = 21, val label: String = "fresh") : KPojo

/**
 * The conflict callback receives the same insert object twice at runtime. Only the
 * compiler's symbol binding can distinguish the current column from the incoming value.
 * Rendering must leave the immutable row and its INSERT parameter values intact.
 */
fun box(): String {
    val row = ImmutableCounter()
    val (sql, params) = row.upsert().onConflict { it.id }.update { current, incoming ->
        current.label = incoming.label
        current.score += 1
    }.build(WriteDialect)
    // Restrict checks to the update clause so the INSERT columns cannot mask a lost assignment.
    val assignments = sql.substringAfter("DO UPDATE SET", "")
    check("EXCLUDED." in assignments && "label" in assignments) { sql }
    check("score" in assignments && " + 1" in assignments) { sql }
    check("fresh" in params.values && 21 in params.values) { params }
    verifyConditionalWrite(row)
    verifyReturnedIncrement(row)
    check(row == ImmutableCounter()) { row }
    verifyCompiledScalarAssignment(row)
    return "OK"
}

/** A scalar SET slot and a predicate slot retain separate current values across builds. */
private fun verifyCompiledScalarAssignment(row: ImmutableCounter) {
    fun updateWith(id: Int, score: Int): Pair<String, Map<String, Any?>> {
        val (sql, values) = row.where { it.id == id }.update { target -> target.score = score }.build(WriteDialect)
        return sql to values
    }

    val first = updateWith(31, 101)
    val second = updateWith(47, 202)
    check(first.first.contains("WHERE")) { first.first }
    check(second.first.contains("WHERE")) { second.first }
    check(first.second.keys.count { it.startsWith("__kronos_bound_") } == 2) { first.second }
    check(second.second.keys.count { it.startsWith("__kronos_bound_") } == 2) { second.second }
    check(first.second.values.toSet() == setOf(31, 101)) { first.second }
    check(second.second.values.toSet() == setOf(47, 202)) { second.second }
}

/** Exercise both paths of a captured gate without evaluating the SQL CASE against the row. */
private fun verifyConditionalWrite(row: ImmutableCounter) {
    for (enabled in listOf(true, false)) {
        val (sql, params) = row.where { it.id == 17 }.update { target ->
            var threshold = 8
            threshold = threshold + 2
            if (enabled) {
                target.label = if (target.score >= threshold) "gold" else "silver"
            } else {
                target.score -= 3
            }
        }.build(WriteDialect)
        // A conditional assignment must never erase the filter or record the untaken branch.
        check("WHERE" in sql && 17 in params.values) { sql }
        check(("CASE WHEN" in sql) == enabled) { sql }
        check((" - 3" in sql) != enabled) { sql }
    }
}

/**
 * A returned increment must stay inside the original try/finally. The cleanup can observe the
 * recorder, while the next statement can run only if the callback fell through.
 */
private fun verifyReturnedIncrement(row: ImmutableCounter) {
    var scope: KTableForSet<ImmutableCounter>? = null
    var cleaned = false
    row.afterSet assign@{ target ->
        try {
            // Use the explicit operator invocation because Kotlin assignment syntax is not a value.
            if (row.id == 7) return@assign target.score.plusAssign(4)
            target.score.minusAssign(2)
        } finally {
            scope = this
            cleaned = true
        }
    }
    check(cleaned)
    val recorded = checkNotNull(scope)
    check(recorded.plusAssignFields.single().second == 4)
    check(recorded.minusAssignFields.isEmpty())
}
