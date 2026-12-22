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

interface RowContract : KPojo

interface Label {
    fun label(): String
}

class TargetRow(var id: Int = 1) : RowContract, Label {
    override fun label() = "target"
}

class ForwardingRow(target: KPojo) : KPojo by target

class ForwardingContract(target: RowContract) : RowContract by target

class IndependentRow(target: TargetRow) : KPojo, Label by target {
    var local = 5
}

/**
 * An ordinary KPojo delegate forwards storage and mutable metadata in both
 * directions. An empty generated wrapper would lose the target's id and table.
 */
private fun verifyForwarding(row: KPojo, target: TargetRow) {
    check(row["id"] == target.id)
    row["id"] = 7
    check(target.id == 7)
    target.id = 8
    check(row.toDataMap()["id"] == 8)
    // Returning the same column list proves that metadata belongs to the target.
    check(row.__columns === target.__columns)
    row.__tableName = "renamed"
    check(target.__tableName == "renamed")
}

/** A delegate implementing two interfaces supplies only the interface named before by. */
private fun verifyIndependent(row: KPojo, target: TargetRow) {
    check((row as Label).label() == "target")
    check(row.__columns.map { it.name } == listOf("local"))
    row["local"] = 6
    check(row.toDataMap()["local"] == 6)
    check(row["id"] == null && target.id == 1)
}

/** Exercise named and anonymous owners independently of the member implementation verifier. */
fun box(): String {
    TargetRow().let { verifyForwarding(ForwardingRow(it), it) }
    TargetRow().let { verifyForwarding(ForwardingContract(it), it) }
    TargetRow().let { verifyForwarding(object : KPojo by it {}, it) }
    val target = TargetRow()
    verifyIndependent(IndependentRow(target), target)
    verifyIndependent(object : KPojo, Label by target {
        var local = 5
    }, target)
    return "OK"
}
