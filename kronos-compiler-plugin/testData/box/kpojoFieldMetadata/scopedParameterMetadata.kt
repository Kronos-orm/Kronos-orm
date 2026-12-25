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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeInfo

open class PayloadBase<A, B> {
    var values: A? = null
    var lookup: B? = null
    var history: List<A?> = emptyList()
}

open class BoundPayload<E : Iterable<String>, A : E, B : Map<String, Int>> : PayloadBase<A, B>()

/**
 * Bind every parameter before the local model implements KPojo. Kotlin treats a
 * class capturing a generic function's arguments as generic even if its own
 * declaration has no explicit parameters. That case belongs in the diagnostic suite.
 */
private fun scopedMetadata(): Map<String, StaticTypeInfo> {
    class ScopedRow : BoundPayload<Iterable<String>, List<String>, Map<String, Int>>(), KPojo
    return ScopedRow().__columns.associate { it.name to checkNotNull(it.typeInfo) }
}

/**
 * The intermediate bound permits any Iterable<String>, but the concrete model
 * uses List<String>. Both the direct supertype and the nested field must retain
 * that substitution, including nullability and the exact element descriptor.
 */
fun box(): String {
    val fields = scopedMetadata()
    val values = fields.getValue("values")
    check(values.type.key == "kotlin.collections.List")
    check(values.type.nullable)
    val parent = values.directSupertypes.single { it.key == "kotlin.collections.Collection" }
    check(parent.arguments.single().type == values.elementType)
    check(values.containerKind == StaticContainerKind.ITERABLE)
    check(values.elementType?.key == "kotlin.String")
    check(fields.getValue("history").type.arguments.single().type == values.type)

    // Map bounds supply keys and values through arguments, never an iterable element.
    val lookup = fields.getValue("lookup")
    check(lookup.type.key == "kotlin.collections.Map")
    check(lookup.type.nullable)
    check(lookup.type.arguments.map { it.type?.key } == listOf("kotlin.String", "kotlin.Int"))
    check(lookup.containerKind == StaticContainerKind.MAP)
    check(lookup.elementType == null)
    return "OK"
}
