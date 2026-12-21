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

// Verifies scalar subquery diagnostics across sort candidate forms.

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.map

@Table("tb_projection_candidate_user")
data class ProjectionCandidateUser(
    var id: Int? = null,
    var status: Int? = null,
) : KPojo

@Table("tb_projection_candidate_order")
data class ProjectionCandidateOrder(
    var id: Int? = null,
    var userId: Int? = null,
    var status: Int? = null,
) : KPojo

fun invalidScalarSortWithoutLimit() {
    ProjectionCandidateUser()
        .map()
        .<!DEPRECATION!>orderBy<!> {
            <!KRONOS_SCALAR_SUBQUERY_REQUIRES_LIMIT!>ProjectionCandidateOrder()
                .map { order -> order.status }
                .where { order -> order.userId == it.id }<!>
                .desc()
        }
}

fun validScalarCandidateFormsWithLimit() {
    ProjectionCandidateUser()
        .map()
        .<!DEPRECATION!>orderBy<!> {
            ProjectionCandidateOrder()
                .map { order -> order.status }
                .where { order -> order.userId == it.id }
                .take(1)
                .asc()
        }
}
