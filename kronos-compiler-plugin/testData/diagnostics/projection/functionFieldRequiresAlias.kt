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

// Verifies non-field select items must declare .alias("name").

import com.kotlinorm.annotations.Table
import com.kotlinorm.functions.bundled.exts.StringFunctions.length
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select

@Table("tb_projection_diag_user")
data class ProjectionDiagUser(
    var id: Int? = null,
    var username: String? = null,
) : KPojo

fun invalidFunctionProjection() {
    ProjectionDiagUser()
        .select { [it.id, <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>length(it.username)<!>] }
}

fun invalidFunctionProjectionWithSourceMinusList() {
    ProjectionDiagUser()
        .select { [it - listOf(it.id), <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>length(it.username)<!>] }
}

fun invalidFunctionInsideSourceMinusList() {
    ProjectionDiagUser()
        .select { <!KRONOS_SELECT_ITEM_REQUIRES_ALIAS!>it - listOf(length(it.username))<!> }
}

fun projectedAliasesKeepTheirTypes() {
    val row = ProjectionDiagUser().select { [it.id to "ID", it.username alias "label"] }.first()
    val id: Int? = row.ID
    val label: String? = row.label
    println(id to label)
}
