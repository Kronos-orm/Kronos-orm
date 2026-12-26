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

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.ColumnType
import com.kotlinorm.annotations.DateTimeFormat
import com.kotlinorm.annotations.Default
import com.kotlinorm.annotations.Ignore
import com.kotlinorm.annotations.LogicDelete
import com.kotlinorm.annotations.NonNull
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.TableIndex
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.enums.CascadeDeleteAction
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf

class EventOwner(var tenant: String = "", var id: Long = 0) : KPojo

// A plain class deliberately has no Kronos FIR entity metadata. The IR test
// extension asks the backend to materialize its annotated schema directly.
@Table("event_history", naming = Naming.LINE_HUMP)
@TableIndex("by_time", ["created"])
@TableIndex("by_owner", ["tenant", "owner"], "UNIQUE", "BTREE", true)
class EventSchema<A, B> {
    @PrimaryKey(identity = true) var eventId: Long? = null
    @PrimaryKey var tenant: String = ""
    @Column("owner") @NonNull var ownerId: Long? = null
    @DateTimeFormat("yyyy-MM-dd") var created: String? = null
    @Default("0.00") @ColumnType(KColumnType.DECIMAL, 12, 2) var amount: Double = 0.0

    @Ignore var hidden: String = ""
    @Ignore([]) var retained: String = ""
    @Column(naming = Naming.NONE) @Ignore([IgnoreAction.SELECT]) var internalCode: String = ""
    val computed: String get() = tenant
    val delegated: String by lazy { tenant }

    @Cascade(
        properties = ["tenant", "ownerId"],
        targetProperties = ["tenant", "id"],
        onDelete = CascadeDeleteAction.SET_DEFAULT,
        defaultValue = ["public", "0"],
        usage = [KOperationType.SELECT, KOperationType.UPDATE],
    )
    var relation: EventOwner? = null

    @Cascade(["ownerId"], ["id"]) var implicit: EventOwner? = null
    @Cascade(["ownerId"], ["id"], usage = [], defaultValue = []) var inactive: EventOwner? = null
    @Serialize var snapshot: List<EventOwner>? = null
    var children: Array<EventOwner>? = null
    var byId: Map<Long, EventOwner>? = null

    fun <A> mirror(value: A): A = value
    fun key(value: B): B = value
}

class SoftDeleteSchema {
    @LogicDelete @Column("is_removed") var removed: Boolean = false
}

class DisabledFieldSchema {
    @LogicDelete(false) @Column("was_removed") var removed: Boolean = false
}

@LogicDelete(false)
class DisabledTableSchema {
    @LogicDelete var removed: Boolean = false
}

private fun generatedDefaultDelete(): KronosCommonStrategy = error("Missing default strategy")
private fun generatedSoftDelete(): KronosCommonStrategy = error("Missing property strategy")
private fun generatedDisabledField(): KronosCommonStrategy = error("Missing disabled property strategy")
private fun generatedDisabledTable(): KronosCommonStrategy = error("Missing table override")

/** A disabled property keeps its mapping. Disabling the whole table must discard even an enabled property. */
private fun verifyDeleteStrategies() {
    check(generatedDefaultDelete() === Kronos.logicDeleteStrategy)
    val active = generatedSoftDelete()
    check(active.enabled && active.field.name == "removed" && active.field.columnName == "is_removed")
    check(active.field.kType == typeOf<Boolean>())
    val disabled = generatedDisabledField()
    check(!disabled.enabled && disabled.field.name == "removed" && disabled.field.columnName == "was_removed")
    val overridden = generatedDisabledTable()
    check(!overridden.enabled && overridden.field.name.isEmpty() && overridden.field.columnName.isEmpty())
}

private fun generatedColumns(): MutableList<Field> = error("Missing IR column initializer")
private fun generatedTable(): String = error("Missing IR table initializer")
private fun generatedIndexes(): MutableList<KTableIndex> = error("Missing IR index initializer")

/** Exercise the backend without a projection template. The table rule applies only to implicit names. */
private fun verifyColumns(fields: Map<String, Field>) {
    check(fields.values.all { it.tableName == "event_history" })
    val id = fields.getValue("eventId")
    check(id.columnName == "event_id" && id.primaryKey == PrimaryKeyType.IDENTITY)
    check(!id.nullable && id.kType == typeOf<Long?>())
    check(fields.getValue("tenant").primaryKey == PrimaryKeyType.DEFAULT)
    val owner = fields.getValue("ownerId")
    check(owner.columnName == "owner" && !owner.nullable)
    check(fields.getValue("created").dateFormat == "yyyy-MM-dd")

    // Explicit SQL metadata must override the Kotlin Double mapping without losing dimensions.
    val amount = fields.getValue("amount")
    check(amount.type == KColumnType.DECIMAL && amount.defaultValue == "0.00")
    check(amount.length == 12 && amount.scale == 2)
}

/** An omitted ignore mask excludes the whole field. A delegate must never advertise Lazy as its codec type. */
private fun verifyStorage(fields: Map<String, Field>) {
    check("hidden" !in fields)
    check(IgnoreAction.SELECT !in fields.getValue("retained").ignoreRules)
    val code = fields.getValue("internalCode")
    check(code.columnName == "internalCode" && IgnoreAction.SELECT in code.ignoreRules)
    check(fields.getValue("computed").kType == typeOf<Any?>())
    val delegated = fields.getValue("delegated")
    check(delegated.kType == null && delegated.typeInfo == null)
    val snapshot = fields.getValue("snapshot")
    check(snapshot.serializable && snapshot.isColumn)
    check(!fields.getValue("children").isColumn)
    check(fields.getValue("byId").isColumn)
}

/** Check the order of cloned string and enum arrays, including omitted versus explicitly empty usage. */
private fun verifyCascades(fields: Map<String, Field>) {
    val field = fields.getValue("relation")
    check(!field.isColumn)
    val relation = checkNotNull(field.cascade)
    check(relation.properties.toList() == listOf("tenant", "ownerId"))
    check(relation.targetProperties.toList() == listOf("tenant", "id"))
    check(relation.onDelete == CascadeDeleteAction.SET_DEFAULT)
    check(relation.defaultValue.toList() == listOf("public", "0"))
    check(relation.usage.toList() == listOf(KOperationType.SELECT, KOperationType.UPDATE))

    // Omission delegates to the KCascade constructor. Explicit empty arrays disable usage.
    val implicit = checkNotNull(fields.getValue("implicit").cascade)
    check(implicit.onDelete == CascadeDeleteAction.NO_ACTION)
    check(KOperationType.SELECT in implicit.usage)
    val inactive = checkNotNull(fields.getValue("inactive").cascade)
    check(inactive.usage.isEmpty() && inactive.defaultValue.isEmpty())
}

/** The first index omits every optional parameter. The second exercises explicit values and order. */
fun box(): String {
    val fields = generatedColumns().associateBy { it.name }
    verifyColumns(fields)
    // Independent IR initializers must read a common scalar graph, even for nullable columns.
    val next = generatedColumns().associateBy { it.name }
    for (name in listOf("eventId", "tenant", "amount")) {
        val info = checkNotNull(fields.getValue(name).typeInfo)
        check(info === next.getValue(name).typeInfo) { "Repeated metadata for $name was $info" }
    }
    verifyDeleteStrategies()
    verifyStorage(fields)
    verifyCascades(fields)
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
