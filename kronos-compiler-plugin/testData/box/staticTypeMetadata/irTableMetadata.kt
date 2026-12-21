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

package metadatatest

import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.TableIndex
import com.kotlinorm.beans.dsl.KTableIndex

// A plain class deliberately has no Kronos FIR entity metadata. The IR test
// extension asks the backend to materialize its annotated schema directly.
@Table("event_history")
@TableIndex("by_time", ["created"])
@TableIndex("by_owner", ["tenant", "owner"], "UNIQUE", "BTREE", true)
class EventSchema<A, B> {
    fun <A> mirror(value: A): A = value
    fun key(value: B): B = value
}

private fun generatedTable(): String = error("Missing IR table initializer")
private fun generatedIndexes(): MutableList<KTableIndex> = error("Missing IR index initializer")

/** The first index omits every optional parameter. The second exercises explicit values and order. */
fun box(): String {
    check(generatedTable() == "event_history")
    val indexes = generatedIndexes()
    check(indexes.map { it.name } == listOf("by_time", "by_owner"))
    val simple = indexes.first()
    check(simple.columns.contentEquals(arrayOf("created")))
    check(simple.type == "" && simple.method == "" && !simple.concurrently)
    val compound = indexes.last()
    check(compound.columns.contentEquals(arrayOf("tenant", "owner")))
    check(compound.type == "UNIQUE" && compound.method == "BTREE" && compound.concurrently)
    return "OK"
}
