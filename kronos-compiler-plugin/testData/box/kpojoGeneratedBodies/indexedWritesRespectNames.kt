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

// Verifies indexed writes have exactly the same storage and dispatch behavior as KPojo.set.

import com.kotlinorm.annotations.Ignore
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.interfaces.KPojo

class IndexedWriteRow : KPojo {
    val id: Int? = null
    @Ignore([IgnoreAction.ALL]) var skipped: String? = null
    @Ignore([IgnoreAction.SELECT]) var hidden: String? = null
    val computed: String get() = error("computed getter called")
    var text: String? = null
        set(value) { field = value?.trim() }
    val active: Boolean = false
}

@JvmInline
value class RowKey(val raw: Long)

class KeyRow(var key: RowKey? = null) : KPojo

class ManualWriter : KPojo {
    var id: Int = 0
    override fun set(name: String, value: Any?) {
        if (name == "id") id = (value as Int) + 1
    }
}

open class WriterBase(var id: Int = 0) : KPojo

class WriterChild : WriterBase() {
    override fun set(name: String, value: Any?) {
        if (name == "id") id = (value as Int) * 2
    }
}

fun box(): String {
    val row = IndexedWriteRow()
    row.__kSetAt(0, "id", 4)
    row.__kSetAt(1, "computed", "ignored")
    row.__kSetAt(2, "text", " raw ")
    row.__kSetAt(3, "active", true)
    if (row.id != 4 || row.text != " raw " || !row.active || row["computed"] != null) {
        return "Fail: direct assignments were ${row.toDataMap()}"
    }

    row.__columns.reverse()
    row.__kSetAt(0, "text", " next ")
    row.__kSetAt(2, "id", 12)
    row.__kSetAt(0, "unknown", 99)
    row.__kSetAt(-1, "hidden", "manual")
    row.__kSetAt(99, "skipped", "direct")
    if (row.id != 12 || row.text != " next " || row.hidden != "manual" || row.skipped != "direct") {
        return "Fail: fallback assignments were ${row.toDataMap()}, skipped=${row.skipped}"
    }
    row.__kSetAt(0, "id", null)
    row.__kSetAt(2, "text", 42)
    if (row.id != null || row.text != null) return "Fail: nullable casts were ${row.id}, ${row.text}"

    val keyRow = KeyRow()
    keyRow.__kSetAt(0, "key", RowKey(18L))
    if (keyRow.key != RowKey(18L)) return "Fail: value class was ${keyRow.key}"
    keyRow.__kSetAt(0, "key", 29L)
    if (keyRow.key != null) return "Fail: raw Long survived a value class safe cast"

    val manual = ManualWriter()
    val inherited = WriterChild()
    for (target in listOf<KPojo>(manual, inherited)) target.__kSetAt(0, "id", 7)
    if (manual.id != 8 || inherited.id != 14) return "Fail: custom writers were ${manual.id}, ${inherited.id}"
    return "OK"
}
