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

import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.find
import com.kotlinorm.orm.select.select

data class ShapeSource(var id: Int? = null, var label: String? = null) : KPojo

data class ShapeTarget(
    @PrimaryKey(identity = true) var key: Int? = null,
    var sourceId: Int? = null,
    var name: String? = null
) : KPojo

/** Neither nullable terminal turns an entity or a two-column result into one SQL expression. */
fun invalidNullableTerminals() {
    ShapeTarget().select {
        [
            <!KRONOS_SCALAR_SUBQUERY_REQUIRES_SINGLE_COLUMN!>ShapeSource().select { [it.id, it.label] }.firstOrNull()<!> to "pair",
            <!KRONOS_SCALAR_SUBQUERY_REQUIRES_SINGLE_COLUMN!>ShapeSource().select().find { it.id == 5 }<!> to "entity"
        ]
    }
}

/** Compare each mapping row with the two non-identity target fields, including later rows. */
fun invalidMatrixCells() {
    ShapeSource().select().insertInto<ShapeTarget> {
        [[it.id, null], [<!KRONOS_INSERT_SELECT_VALUE_TYPE_MISMATCH!>it.label<!>, "second"]]
    }
    ShapeSource().select().insertInto<ShapeTarget> {
        <!KRONOS_INSERT_SELECT_VALUE_COUNT_MISMATCH!>[[it.id], [it.id]]<!>
    }
}

/** Explicit nulls and correctly typed literals may be mixed with source columns. */
fun validMatrixCells() {
    ShapeSource().select().insertInto<ShapeTarget> {
        [[it.id, null], [it.id, "second"], [null, it.label]]
    }
}
