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

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.Version
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.NamingStrategy
import com.kotlinorm.utils.GeneratedColumnTemplate
import com.kotlinorm.utils.GeneratedRelationTypes
import kotlin.reflect.typeOf

class ConstructionRow(@Version var revision: Int = 1) : KPojo
class EmptyRow : KPojo

open class RelationBase<T> {
    var inherited: T? = null
}

class RelationRow : RelationBase<Long>(), KPojo {
    @Cascade(["inherited"], ["revision"], defaultValue = ["0"], usage = [KOperationType.SELECT])
    var children: List<ConstructionRow> = emptyList()

    val label: String by lazy { error("reading metadata must not invoke a property delegate") }
}

class TreeRow : KPojo {
    @Cascade(["parentId"], ["id"])
    var parent: TreeRow? = null
    var id: Long = 0
    var parentId: Long? = null
    @Cascade(["id"], ["parentId"], defaultValue = ["0"], usage = [KOperationType.SELECT])
    var children: List<TreeRow?>? = null
}

/**
 * Confirm that the FIR-generated holder actually owns a template even for a
 * recursive entity. Intervening scalar fields must not consume relation slots.
 * Reading one policy before iterating the other row must preserve isolation.
 */
private fun verifyRelationTemplate() {
    val first = TreeRow()
    val second = TreeRow()
    check(TreeRow::class.java.declaredClasses.any { holder ->
        holder.declaredFields.any { it.type == GeneratedColumnTemplate::class.java } &&
            holder.declaredFields.count { it.type == GeneratedRelationTypes::class.java } == 1
    })
    // Do not instantiate a second TreeRow to discover the recursive element type.
    val children = first.__columns.single { it.name == "children" }
    check(children.kType == typeOf<List<TreeRow?>?>())
    check(children.elementKType == typeOf<TreeRow?>())
    check(first.__columns.single { it.name == "parent" }.kType == typeOf<TreeRow?>())
    val policy = checkNotNull(children.cascade)
    policy.properties[0] = "changed"
    policy.usage[0] = KOperationType.DELETE
    val sibling = second.__columns.single { it.name == "children" }
    check(sibling !== children && sibling.typeInfo === children.typeInfo)
    check(checkNotNull(sibling.cascade).properties.single() == "id")
    check(checkNotNull(sibling.cascade).usage.single() == KOperationType.SELECT)
}

private class CountingNames : NamingStrategy {
    var calls = 0
    override fun db2k(name: String) = name
    override fun k2db(name: String) = "${name}_${++calls}"
}

/**
 * A naming strategy may be stateful. Capture both the column and strategy names
 * during construction and resolve the global strategy at the same point in time.
 */
private fun configuredRow(): ConstructionRow {
    val naming = CountingNames()
    val original = Kronos.naming.column
    val previousDelete = Kronos.logicDeleteStrategy
    val replacement = KronosCommonStrategy(true, Field("hidden", "hidden"))
    val row = try {
        Kronos.naming.column = naming
        Kronos.logicDeleteStrategy = replacement
        ConstructionRow().also { check(naming.calls == 2) }
    } finally {
        Kronos.naming.column = original
        Kronos.logicDeleteStrategy = previousDelete
    }
    // Reading after restoration must still expose exactly the two construction results.
    check(row.__logicDelete === replacement)
    val names = setOf(row.__columns.single().columnName, row.__optimisticLock.field.columnName)
    check(names == setOf("revision_1", "revision_2"))
    return row
}

/**
 * Reuse the empty argument and variance lists of a scalar descriptor without
 * sharing any user-mutable column list, strategy instance or strategy field.
 */
private fun verifyRows() {
    val first = configuredRow()
    val second = ConstructionRow()
    val column = first.__columns.single()
    val other = second.__columns.single()
    val info = checkNotNull(column.typeInfo)
    val next = checkNotNull(other.typeInfo)
    check(info === next)
    check(info === first.__optimisticLock.field.typeInfo)
    check(info.type.arguments === next.type.arguments)
    check(info.declarationVariances === next.declarationVariances)

    // Each mutation must remain local even when both fields describe the same property.
    column.name = "changed"
    first.__optimisticLock.field.name = "updated"
    first.__optimisticLock.enabled = false
    check(other.name == "revision")
    check(second.__optimisticLock.enabled)
    check(second.__optimisticLock.field.name == "revision")
    check(column.name == "changed")
}

/**
 * Repeatedly construct the same model. A shared nested cascade array would leak
 * an earlier mutation into another row even if the outer Field had been copied.
 */
private fun verifyCascadeIsolation() {
    val rows = List(4) { RelationRow() }
    val first = rows.first().__columns.single { it.name == "children" }
    val changed = checkNotNull(first.cascade)
    changed.properties[0] = "other"
    changed.targetProperties[0] = "other"
    changed.defaultValue[0] = "1"
    changed.usage[0] = KOperationType.DELETE

    // Include a row constructed after the mutation to catch mutable templates.
    for (row in rows.drop(1) + RelationRow()) {
        val fields = row.__columns.associateBy { it.name }
        check(fields.getValue("inherited").kType == typeOf<Long?>())
        check(fields.getValue("label").kType == null)
        val children = fields.getValue("children")
        check(children.typeInfo === first.typeInfo)
        verifyRelation(children)
    }
}

/** Descriptor collection shape and reflection must agree without reading the underlying data. */
private fun verifyRelation(field: Field) {
    check(field.cascadeIsCollectionOrArray)
    check(field.elementKType == typeOf<ConstructionRow>())
    val cascade = checkNotNull(field.cascade)
    check(cascade.properties.single() == "inherited")
    check(cascade.targetProperties.single() == "revision")
    check(cascade.defaultValue.single() == "0")
    check(cascade.usage.single() == KOperationType.SELECT)
}

/**
 * Both empty lists must allow additions and remain independent. Replacing one
 * with an application-owned list must retain the caller's exact reference.
 */
fun box(): String {
    verifyRows()
    verifyCascadeIsolation()
    verifyRelationTemplate()
    val first = EmptyRow()
    val second = EmptyRow()
    first.__columns.add(Field("added", "added"))
    first.__tableIndexes.add(KTableIndex("idx", arrayOf("added")))
    check(second.__columns.isEmpty() && second.__tableIndexes.isEmpty())
    val replacement = mutableListOf<Field>()
    first.__columns = replacement
    check(first.__columns === replacement)
    return "OK"
}
