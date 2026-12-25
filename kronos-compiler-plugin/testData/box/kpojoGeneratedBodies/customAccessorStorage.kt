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

import com.kotlinorm.interfaces.KPojo

interface StoredModel : KPojo

class StoredName(initial: String) : StoredModel {
    var name: String? = initial
        get() = field?.uppercase()
        set(value) {
            field = value?.trim()
        }

    val immutable: String? = "before"
    val computed: String get() = error("computed getter must not run")
    val delegated: String by lazy { error("delegate must not run") }
}

/**
 * Exercise both access paths for the same field, then check that map export
 * uses raw storage in declaration order. A nullable val and a mismatched
 * dynamic value verify that assignments use field storage and a safe cast.
 */
fun box(): String {
    val row = StoredName("Ada")
    if (row.name != "ADA") return "Fail: source getter did not transform the stored value"
    if (row["name"] != "Ada") return "Fail: dynamic get invoked the source getter"

    row["name"] = " Grace "
    row["immutable"] = "after"
    row["missing"] = "ignored"
    if (row.name != " GRACE ") return "Fail: dynamic set invoked the source setter"
    if (row.immutable != "after") return "Fail: dynamic set did not update val storage"
    if (row["missing"] != null) return "Fail: dynamic set added an unknown property"

    return verifyExport(row)
}

/**
 * Computed and delegated properties participate in column metadata but do not
 * provide writable storage. Check export order before attempting an incompatible write.
 */
private fun verifyExport(row: StoredName): String {
    // A SQL field need not be a writable Kotlin slot. Never expose a delegate object.
    val columns = row.__columns.map { it.name }
    if (columns != listOf("name", "immutable", "computed", "delegated")) return "Fail: columns were $columns"
    row["computed"] = "ignored"
    row["delegated"] = "ignored"
    if (row["computed"] != null || row["delegated"] != null) return "Fail: unexpected storage"

    val data = row.toDataMap()
    if (data.entries.map { it.key to it.value } != listOf("name" to " Grace ", "immutable" to "after")) {
        return "Fail: export lost field order or returned an accessor result: $data"
    }
    row["name"] = 42
    if (row["name"] != null) return "Fail: a nonmatching value should be safe-cast to null"
    return "OK"
}
