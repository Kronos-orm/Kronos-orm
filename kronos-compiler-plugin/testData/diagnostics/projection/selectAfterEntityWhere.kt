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

// Derived selects are valid. The editor hint must never appear in CLI diagnostics.

import com.kotlinorm.annotations.Table
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.select.qualify
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select

@Table("tb_projection_diag_user")
data class ProjectionDiagUser(
    var id: Int? = null,
    var username: String? = null,
) : KPojo

fun queryBoundaries() {
    val rows = ProjectionDiagUser().where { it.id == 1 }
    rows.select { [it.id] }.qualify { it.id == 1 }
    ProjectionDiagUser().where().select()
    // A real SELECT can still be used as a derived source. CLI emits no INFO here.
    val query = ProjectionDiagUser().select { [it.id] }.where { it.id == 1 }
    query.select()
    query.qualify { it.<!UNRESOLVED_REFERENCE!>username<!> == "Ada" }
}
