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

// Verifies inherited KPojo members coexist with unrelated source and inherited overloads.
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf

interface EntityBase : KPojo {
    operator fun get(index: Int): String = "index-$index"
}

/** indirect entity */
class IndirectEntity(var title: String? = null) : EntityBase {
    fun toDataMap(prefix: String) = mapOf(prefix + "title" to title)
    operator fun set(index: Int, value: String) { title = "$index-$value" }
}

fun box(): String {
    val entity = IndirectEntity()
    entity[2] = "initial"
    if (entity["title"] != "2-initial") return "Fail: generated getter returned ${entity["title"]}"
    if (entity[3] != "index-3") return "Fail: inherited overload returned ${entity[3]}"
    entity["title"] = "updated"
    if (entity.toDataMap("x_") != mapOf("x_title" to "updated")) return "Fail: source overload"
    if (entity.toDataMap() != mapOf("title" to "updated")) return "Fail: generated map was ${entity.toDataMap()}"
    if (entity.__kType != typeOf<IndirectEntity>()) return "Fail: type was ${entity.__kType}"
    return "OK"
}
