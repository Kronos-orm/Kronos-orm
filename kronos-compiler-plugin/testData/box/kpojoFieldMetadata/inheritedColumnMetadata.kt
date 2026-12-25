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

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.Version
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf

interface LabelSource {
    @Column("base_label")
    val label: String get() = "base"
}

interface OriginalLabel : LabelSource

interface CustomLabel : LabelSource {
    @Column("custom_label")
    override val label: String get() = "custom"
}

class LeftFirst : OriginalLabel, CustomLabel, KPojo
class RightFirst : CustomLabel, OriginalLabel, KPojo

open class Base<T> {
    @Column("stored_items")
    @Serialize
    var items: T? = null

    @Column("parent_label")
    open val label: String = "parent"
    private val privateValue: Int = 1
}

open class Middle<U> : Base<List<U?>>() {
    @Version
    @Column("row_version")
    var revision: U? = null
}

@Table("inherited_users")
class InheritedUser : Middle<Long>(), KPojo {
    val id: Int = 0

    @Column("user_label")
    override val label: String = "user"
}

/**
 * Child declarations win by name. The remaining columns follow their owning
 * classes from nearest to furthest, retaining each generic binding along the way.
 * Check SQL inference, Kotlin reflection and static metadata independently.
 */
fun box(): String {
    // Parent order cannot change which declaration supplies the column annotation.
    for (model in listOf<KPojo>(LeftFirst(), RightFirst())) {
        if (model.__columns.singleOrNull()?.columnName != "custom_label") return "Fail: diamond override"
    }

    val user = InheritedUser()
    val names = user.__columns.map { it.name }
    if (names != listOf("id", "label", "revision", "items")) return "Fail: column order was $names"
    val columns = user.__columns.associateBy { it.name }
    if (columns.getValue("label").columnName != "user_label") return "Fail: inherited label won"

    verifyVersion(user, columns.getValue("revision"))?.let { return it }
    return verifyItems(columns.getValue("items"))
}

/** Check that the inherited version strategy uses the child's table and resolved type. */
private fun verifyVersion(user: InheritedUser, revision: Field): String? {
    // A strategy inherited from Middle<U> must bind the child's table and Long type.
    if (revision.type != KColumnType.BIGINT || revision.kType != typeOf<Long?>()) return "Fail: revision type"
    val strategy = user.__optimisticLock
    if (!strategy.enabled || strategy.field.columnName != "row_version" ||
        strategy.field.tableName != "inherited_users" || strategy.field.kType != revision.kType
    ) return "Fail: inherited version strategy"

    return null
}

/** Verify annotation inheritance separately from the descriptor built after generic substitution. */
private fun verifyItems(items: Field): String {
    // Both the nullable collection and its nullable element survive two substitutions.
    if (!items.serializable || items.columnName != "stored_items") return "Fail: inherited annotations"
    if (items.kType != typeOf<List<Long?>?>()) return "Fail: inherited KType was ${items.kType}"
    return verifyItemDescriptor(items)
}

/** The collection and its element each retain their own nullability and element metadata. */
private fun verifyItemDescriptor(items: Field): String {
    val info = items.typeInfo ?: return "Fail: missing inherited type descriptor"
    val element = info.type.arguments.single().type ?: return "Fail: missing inherited type argument"
    if (!info.type.nullable || element.key != "kotlin.Long" || !element.nullable || info.elementType != element) {
        return "Fail: inherited descriptor was $info"
    }
    return "OK"
}
