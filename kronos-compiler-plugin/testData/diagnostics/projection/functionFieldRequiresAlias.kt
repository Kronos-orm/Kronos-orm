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
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.upsert.upsert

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
    val row = ProjectionDiagUser().select { [it.id to "ID", it.username alias "label"] }.where { it.id == 1 }.first()
    val id: Int? = row.ID
    val label: String? = row.label
    println(id to label)
}

fun collectionMapRemainsKotlin() {
    val ids: List<Int> = listOf(1, 2).map { it + 1 }
    println(ids)
}

data class ImmutableUpdateRow(val id: Int, val title: String) : KPojo

fun updateOnlyWritesItsOwnRow(captured: ImmutableUpdateRow) {
    captured.where { it.id == 1 }.update { it.title = if (it.id == 1) "a" else "b" }
    captured.where { it.id == 1 }.update <!KRONOS_INVALID_FILTERED_UPDATE!>{ captured.<!VAL_REASSIGNMENT!>title<!> = "outside" }<!>
    captured.<!VAL_REASSIGNMENT!>title<!> = "outside"
}

fun fullProjectionKeepsTheSourceType() {
    val rows: List<ProjectionDiagUser> = ProjectionDiagUser().select().toList()
    println(rows)
}

fun incomingIsReadOnly(captured: ProjectionDiagUser) {
    captured.upsert().onConflict { it.id }.update <!KRONOS_INVALID_CONFLICT_UPDATE!>{ current, incoming ->
        incoming.username = current.username
    }<!>
}

fun filteredUpdateRejectsUntranslatedWrites(captured: ProjectionDiagUser) {
    val rows = ProjectionDiagUser().where { it.id == 1 }
    rows.update <!KRONOS_INVALID_FILTERED_UPDATE!>{ }<!>
    rows.update <!KRONOS_INVALID_FILTERED_UPDATE!>{ captured.username = "outside" }<!>
    rows.update <!KRONOS_INVALID_FILTERED_UPDATE!>{
        it.username = "first"
        captured.username = "outside"
    }<!>
    rows.update { it.username = if (it.id == 1) "a" else "b" }
}
