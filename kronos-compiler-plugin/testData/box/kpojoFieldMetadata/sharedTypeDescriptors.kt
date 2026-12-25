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
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeVariance

class DescriptorRow : KPojo {
    // A real nested class must win its name even if the generator wants the same one.
    object KronosColumnTypes {
        // A const would inline the value and never access the user's object at runtime.
        val marker: String get() = "user"
    }

    var first: List<Long?> = emptyList()
    var repeated: List<Long?> = emptyList()
    var required: List<Long> = emptyList()
    var optional: List<Long?>? = null
    var nested: Map<String, List<Long?>> = emptyMap()
    var projected: Array<out Long?>? = null
    var star: List<*> = emptyList<Any>()
    var next: DescriptorRow? = null
}

/**
 * Keep the complete type graph for a nested collection, including map keys,
 * element nullability and use-site variance. Shared lists cannot expose a
 * mutable array even deep inside an argument or a direct supertype.
 */
private fun verifyNested(info: StaticTypeInfo) {
    val arguments = info.type.arguments
    check(arguments.size == 2)
    check(arguments !is MutableList<*>)
    check(info.directSupertypes !is MutableList<*>)
    check(info.declarationVariances !is MutableList<*>)
    check(arguments.first().type?.key == "kotlin.String")
    // A List<Long?> nested in Map must retain the nullable argument.
    val values = checkNotNull(arguments.last().type)
    check(values.key == "kotlin.collections.List")
    check(values.arguments !is MutableList<*>)
    val element = checkNotNull(values.arguments.single().type)
    check(element.key == "kotlin.Long" && element.nullable)
}

/**
 * Equal types share the complete graph. Different argument or root nullability,
 * stars and out projections cannot collapse into the same descriptor.
 */
private fun verifyDistinctTypes(types: Map<String, StaticTypeInfo>) {
    val first = types.getValue("first")
    check(first === types.getValue("repeated"))
    check(first.elementType?.nullable == true)
    check(types.getValue("required").elementType?.nullable == false)
    check(!first.type.nullable && types.getValue("optional").type.nullable)
    // A recursive field describes a classifier without constructing another row.
    check(types.getValue("next").isKPojo)
    check(types.getValue("star").type.arguments.single().variance == StaticTypeVariance.STAR)
    check(types.getValue("projected").type.arguments.single().variance == StaticTypeVariance.OUT)
}

/** Only immutable descriptors are shared across the entire batch. */
fun box(): String {
    val types = DescriptorRow().__columns.associate { it.name to checkNotNull(it.typeInfo) }
    check(DescriptorRow.KronosColumnTypes.marker == "user")
    verifyDistinctTypes(types)
    verifyNested(types.getValue("nested"))
    repeat(100) {
        for (field in DescriptorRow().__columns) check(field.typeInfo === types.getValue(field.name))
    }
    return "OK"
}
