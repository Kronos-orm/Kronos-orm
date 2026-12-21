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

import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.Ignore
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.enums.CascadeDeleteAction
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo

class RelatedRow(val id: Long = 0, val tenant: String = "") : KPojo

typealias RelatedItems = List<RelatedRow?>

class PolicyOwner : KPojo {
    var tenant: String = ""
    var relatedId: Long = 0

    @Cascade(
        properties = ["tenant", "relatedId"],
        targetProperties = ["tenant", "id"],
        onDelete = CascadeDeleteAction.SET_DEFAULT,
        defaultValue = ["public", "0"],
        usage = [KOperationType.SELECT, KOperationType.UPDATE],
    )
    var relation: RelatedRow? = null

    @Cascade(["relatedId"], ["id"], usage = [], defaultValue = [])
    var inactive: RelatedRow? = null

    @Ignore([])
    var retained: String = "present"

    @Serialize
    var serialized: RelatedItems? = null
    var children: RelatedItems? = null
    var childrenById: Map<Long, RelatedRow>? = null
    var nestedChildren: List<RelatedItems>? = null
}

/**
 * Parallel cascade arrays must retain their ordering. Supplying an empty
 * operation list differs from omitting it and accepting all default operations.
 */
private fun verifyCascade(row: PolicyOwner) {
    val relation = checkNotNull(row.__columns.single { it.name == "relation" }.cascade)
    check(relation.properties.toList() == listOf("tenant", "relatedId"))
    check(relation.targetProperties.toList() == listOf("tenant", "id"))
    check(relation.onDelete == CascadeDeleteAction.SET_DEFAULT)
    check(relation.defaultValue.toList() == listOf("public", "0"))
    check(relation.usage.toList() == listOf(KOperationType.SELECT, KOperationType.UPDATE))

    // Empty annotations must remain empty after generation.
    val inactive = checkNotNull(row.__columns.single { it.name == "inactive" }.cascade)
    check(inactive.usage.isEmpty())
    check(inactive.defaultValue.isEmpty())
}

/**
 * A direct list of entities is a relation unless serialized. Nested collections
 * and maps are ordinary values. An empty ignore mask must preserve both map directions.
 */
fun box(): String {
    val row = PolicyOwner()
    verifyCascade(row)
    val columns = row.__columns.associateBy { it.name }
    check(!columns.getValue("children").isColumn)
    check(columns.getValue("serialized").isColumn)
    check(columns.getValue("childrenById").isColumn)
    check(columns.getValue("nestedChildren").isColumn)

    // An explicit @Ignore([]) is distinct from @Ignore with its default ALL.
    check(row.toDataMap()["retained"] == "present")
    row.fromMapData<PolicyOwner>(mapOf("retained" to "updated"))
    check(row.retained == "updated")
    return "OK"
}
