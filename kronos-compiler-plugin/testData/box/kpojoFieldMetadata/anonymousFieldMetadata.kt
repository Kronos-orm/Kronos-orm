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
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.ColumnType
import com.kotlinorm.annotations.DateTimeFormat
import com.kotlinorm.annotations.Default
import com.kotlinorm.annotations.Ignore
import com.kotlinorm.annotations.NonNull
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.annotations.Version
import com.kotlinorm.enums.CascadeDeleteAction
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf

class Owner(val id: Long = 1L) : KPojo

/**
 * An anonymous object has no named factory declaration. Its annotations still
 * define the same metadata, access rules and strategies as on a named model.
 */
private fun anonymousRow(): KPojo = object : KPojo {
    @PrimaryKey(identity = true)
    var id: Long? = null

    @Version(false)
    @Column("row_version")
    var version: Int = 1

    @NonNull
    @ColumnType(KColumnType.DECIMAL, 12, 3)
    @Default("0.000")
    var amount: Double = 0.0

    @DateTimeFormat("yyyy-MM-dd")
    var created: String? = null

    // Copy the complete relation policy into the generated Field.
    @Cascade(
        ["id"], ["id"], onDelete = CascadeDeleteAction.SET_DEFAULT,
        defaultValue = ["1"], usage = [KOperationType.SELECT],
    )
    var owner: Owner? = null

    @Serialize
    @Ignore([IgnoreAction.TO_MAP, IgnoreAction.FROM_MAP])
    var tags: List<String> = listOf("stable")

    val delegated: String by lazy { error("the delegate is not a stored column value") }
}

/** A field-level disable retains the annotated column and its storage descriptor. */
private fun verifyStrategy(row: KPojo) {
    val policy = row.__optimisticLock
    check(!policy.enabled)
    check(policy.field.columnName == "row_version")
    check(policy.field.kType == typeOf<Int>())
    check(row.__columns.single { it.name == "version" }.columnName == policy.field.columnName)
}

/**
 * Ensure anonymous metadata preserves SQL dimensions, annotation constants
 * and cascade arguments independently of runtime map-conversion behavior.
 */
private fun verifyColumns(row: KPojo) {
    val fields = row.__columns.associateBy { it.name }
    check(fields.getValue("id").primaryKey == PrimaryKeyType.IDENTITY)
    val amount = fields.getValue("amount")
    check(!amount.nullable)
    check(amount.length == 12)
    check(amount.scale == 3)
    check(amount.defaultValue == "0.000")
    check(fields.getValue("created").dateFormat == "yyyy-MM-dd")
    check(fields.getValue("delegated").kType == null)
    check(fields.getValue("tags").serializable)

    // Explicit operation and default arrays must not be replaced by constructor defaults.
    val cascade = checkNotNull(fields.getValue("owner").cascade)
    check(cascade.onDelete == CascadeDeleteAction.SET_DEFAULT)
    check(cascade.defaultValue.toList() == listOf("1"))
    check(cascade.usage.toList() == listOf(KOperationType.SELECT))
}

private interface DisplayLabel {
    fun label(): String
}

private object FixedLabel : DisplayLabel {
    override fun label() = "fixture"
}

/** An unrelated interface delegate must leave KPojo generation in FIR. */
private fun verifyIndependentDelegate() {
    val row = object : KPojo, DisplayLabel by FixedLabel {
        var key: Int = 2
    }
    row["key"] = 9
    check(row.label() == "fixture")
    check(row.toDataMap() == mapOf("key" to 9))
}

/** Generating the other members must preserve source implementations of the KPojo contract. */
private fun verifyExplicitOverrides() {
    val row: KPojo = object : KPojo {
        var value = 1
        override var __tableName = "custom_table"
        override fun get(name: String): Any? = if (name == "value") value * 2 else null
    }
    row["value"] = 7
    check(row["value"] == 14)
    check(row.__tableName == "custom_table")
    check(row.toDataMap() == mapOf("value" to 7))
}

/** An ignore mask affects both map directions without blocking direct key access. */
fun box(): String {
    verifyIndependentDelegate()
    verifyExplicitOverrides()
    val row = anonymousRow()
    verifyColumns(row)
    verifyStrategy(row)
    row.fromMapData<KPojo>(mapOf("tags" to listOf("changed"), "id" to 5L))
    check(row["tags"] == listOf("stable"))
    check("tags" !in row.toDataMap())
    check(row["id"] == 5L)
    return "OK"
}
