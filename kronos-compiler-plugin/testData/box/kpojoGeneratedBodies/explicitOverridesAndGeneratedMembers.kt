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

// Verifies source overrides coexist with generated overrides and metadata stays out of mapped values.
import com.kotlinorm.interfaces.KPojo

class OverrideEntity(var id: Int? = null) : KPojo {
    override fun get(name: String): Any? = if (name == "id") "custom-$id" else null
    override var __tableComment: String
        get() = "custom comment"
        set(value) {}
}

fun box(): String {
    val row = OverrideEntity()
    row["id"] = 42
    if (row["id"] != "custom-42") return "Fail: get returned ${row["id"]}"
    if (row.__tableComment != "custom comment") return "Fail: comment was ${row.__tableComment}"
    val map = row.toDataMap()
    if (map != mapOf("id" to 42)) return "Fail: data was $map"
    val names = row.__columns.map { it.name }
    if (names != listOf("id")) return "Fail: column names were $names"
    return "OK"
}
