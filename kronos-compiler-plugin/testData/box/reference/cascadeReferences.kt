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

// Verifies cascade reference DSL extraction from class-qualified recursive references.

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.types.ToReference
import com.kotlinorm.utils.registerKPojo
import kotlin.reflect.KClass

@Table(name = "tb_ref_carrier")
data class RefCarrier(
    var id: Int? = null,
    @Cascade(["id"], ["carrierId"])
    var cars: List<RefCar>? = null,
) : KPojo

@Table(name = "tb_ref_car")
data class RefCar(
    var id: Int? = null,
    var carrierId: Int? = null,
    @Cascade(["id"], ["carId"])
    var door: RefDoor? = null,
) : KPojo

@Table(name = "tb_ref_door")
data class RefDoor(
    var id: Int? = null,
    var carId: Int? = null,
    @Cascade(["id"], ["doorId"])
    var lock: RefLock? = null,
) : KPojo

@Table(name = "tb_ref_lock")
data class RefLock(
    var id: Int? = null,
    var doorId: Int? = null,
) : KPojo

fun RefCarrier.collectReference(block: ToReference<RefCarrier, Any?>): List<Field> {
    val result = mutableListOf<Field>()
    afterReference {
        block!!(it)
        result += fields
    }
    return result
}

private fun directCascadeReferences() {
    val car = registerKPojo { RefCar() }
    val door = registerKPojo { RefDoor() }
    try {
        val carrier = RefCarrier()
        val clause = carrier.select()
        val statement = clause.toSqlQuery() as SqlQuery.Select
        check(statement.select.size == 1)
        check(clause.cascade { root -> [root::cars, RefCar::door, RefDoor::lock] } === clause)
        check(clause.cascade { listOf(RefCarrier::cars, RefCar::door, RefDoor::lock) } === clause)
        check(clause.toSqlQuery() == statement)
    } finally {
        door.close()
        car.close()
    }
}

private fun indirectCascadeReferences() {
    val carrier = RefCarrier()
    val other = RefCar()
    val clause = carrier.select()
    // A captured receiver cannot be rebound to the root. Preserve the complete selector.
    check(clause.cascade { [it::cars, other::door] } === clause)
    val callback: ToReference<RefCarrier, Any?> = { RefCarrier::cars }
    check(clause.cascade(callback) === clause)
    val cars = carrier.__columns.single { it.name == "cars" }
    var invoked = 0
    clause.cascade {
        invoked++
        addField(cars)
    }
    check(invoked == 1)
}

fun box(): String {
    with(Kronos) {
        naming.column = Naming.LINE_HUMP
        naming.table = Naming.LINE_HUMP
    }

    directCascadeReferences()
    indirectCascadeReferences()

    val result = RefCarrier().collectReference { [RefCarrier::cars, RefCar::door, RefDoor::lock] }
    val names = result.map { it.name }
    val tables = result.map { it.tableName }
    val cascadeColumns = result.map { it.isColumn }
    when {
        names != listOf("cars", "door", "lock") -> return "Fail: refs were $names"
        tables != listOf("tb_ref_carrier", "tb_ref_car", "tb_ref_door") -> return "Fail: tables were $tables"
        cascadeColumns != listOf(false, false, false) -> return "Fail: cascade column flags were $cascadeColumns"
        !result[0].cascadeIsCollectionOrArray -> return "Fail: cars should be marked as collection cascade"
    }

    return verifyCarsType(result.first())
}

private fun verifyCarsType(cars: Field): String {
    val carsKType = cars.kType
    val carsClassifier = carsKType?.classifier as? KClass<*>
    val carsElementType = carsKType?.arguments?.singleOrNull()?.type
    val carsElementClassifier = carsElementType?.classifier as? KClass<*>
    val carsDerivedElementType = cars.elementKType
    val carsDerivedElementClassifier = carsDerivedElementType?.classifier as? KClass<*>

    return when {
        carsClassifier != List::class -> "Fail: cars kType classifier was $carsClassifier"
        carsElementClassifier != RefCar::class -> "Fail: cars kType element was $carsElementType"
        carsDerivedElementType != carsElementType -> "Fail: cars elementKType was $carsDerivedElementType, expected $carsElementType"
        carsDerivedElementClassifier != RefCar::class -> "Fail: cars elementKType classifier was $carsDerivedElementClassifier"
        carsDerivedElementType?.arguments?.isNotEmpty() == true -> "Fail: cars elementKType arguments were ${carsDerivedElementType.arguments}"
        else -> "OK"
    }
}
