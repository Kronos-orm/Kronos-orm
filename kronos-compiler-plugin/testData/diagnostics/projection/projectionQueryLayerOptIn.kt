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

// Verifies nested, derived, and union query layers share the standard duplicate-name opt-in rule.

import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.UnsafeProjectionOverride
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.map
import com.kotlinorm.orm.union.union

@Table("tb_projection_query_layer")
data class ProjectionQueryLayerUser(
    var id: Int? = null,
    var username: String? = null,
) : KPojo

fun invalidNestedProjection() {
    ProjectionQueryLayerUser().map { outer ->
        ProjectionQueryLayerUser().map { inner ->
            [inner.id, inner.<!OPT_IN_USAGE_ERROR!>id<!>]
        }
        outer.id
    }
}

fun invalidDerivedProjection() {
    val source = ProjectionQueryLayerUser().map {
        [it.id.alias("uid"), it.username]
    }

    source.map { [it.uid, it.<!OPT_IN_USAGE_ERROR!>uid<!>] }
}

fun invalidUnionProjection() {
    val source = union(
        ProjectionQueryLayerUser().map { [it.id, it.username] },
        ProjectionQueryLayerUser().map { [it.id, it.username] },
    )

    source.map { [it.id, it.<!OPT_IN_USAGE_ERROR!>id<!>] }
}

@OptIn(UnsafeProjectionOverride::class)
fun optedInQueryLayerDuplicates() {
    val derived = ProjectionQueryLayerUser()
        .map { [it.id.alias("uid"), it.username] }
        .map { [it.uid, it.uid] }
    val unionSource = union(
        ProjectionQueryLayerUser().map { [it.id, it.username] },
        ProjectionQueryLayerUser().map { [it.id, it.username] },
    )

    derived.map { [it.uid, it.uid] }
    unionSource.map { [it.id, it.id] }
}

fun distinctQueryLayerProjectionsDoNotRequireOptIn() {
    val derived = ProjectionQueryLayerUser().map {
        [it.id.alias("uid"), it.username]
    }
    val unionSource = union(
        ProjectionQueryLayerUser().map { [it.id, it.username] },
        ProjectionQueryLayerUser().map { [it.id, it.username] },
    )

    derived.map { [it.uid, it.username] }
    unionSource.map { [it.id, it.username] }
}
