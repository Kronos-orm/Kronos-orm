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

import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.upsert.upsert

data class BoundsRow(var id: Int? = null, var label: String? = null, var score: Int? = null) : KPojo
data class OtherBoundsRow(var id: Int? = null) : KPojo

/** A name computed at runtime cannot declare a Kotlin property, even for a direct field. */
fun nonConstantAliases(label: String) {
    BoundsRow().select { [it.id, <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>it.score.alias(label)<!>] }
    BoundsRow().select { [it.id, <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>it.score to label<!>] }
}

/** Require the subtraction owner and every property reference to identify the source. */
fun invalidExclusions(captured: BoundsRow) {
    BoundsRow().select { <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>captured - it.id<!> }
    BoundsRow().select { <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>it - OtherBoundsRow::id<!> }
    BoundsRow().select { <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>it - listOf(it.id, OtherBoundsRow::id)<!> }
}

/** A whole row expands to its source fields. Re-adding an excluded field is allowed once. */
fun expandedRows() {
    BoundsRow().select { [it, it.<!OPT_IN_USAGE_ERROR!>score<!>] }
    BoundsRow().select { [it - it.id - it.label, it.label, it.id] }
}

/**
 * A non-literal limit does not prove a one-row bound. Windowed counts are per row,
 * unlike a plain aggregate, so they need their own explicit limit.
 */
fun scalarBounds(size: Int) {
    BoundsRow().select {
        <!KRONOS_SCALAR_SUBQUERY_REQUIRES_LIMIT!>BoundsRow().select { it.id }.take(size)<!>.alias("limited")
    }
    // OVER preserves the input cardinality even with no partitioning or ordering.
    BoundsRow().select {
        <!KRONOS_SCALAR_SUBQUERY_REQUIRES_LIMIT!>BoundsRow().select { count().over { }.alias("n") }<!>.alias("windowCount")
    }
    BoundsRow().select { BoundsRow().select { count().alias("n") }.alias("total") }
}

/** Unsupported writes invalidate the complete callback even if it already recorded a valid assignment. */
fun rejectUnownedIncrements(captured: BoundsRow) {
    captured.where { it.id == 1 }.update <!KRONOS_INVALID_FILTERED_UPDATE!>{
        it.label = "first"
        captured.score += 1
    }<!>
    captured.upsert().onConflict { it.id }.update <!KRONOS_INVALID_CONFLICT_UPDATE!>{ current, incoming ->
        current.label = incoming.label
        incoming.score -= 1
    }<!>
}
