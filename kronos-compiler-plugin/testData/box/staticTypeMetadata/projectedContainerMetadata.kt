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

import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeArgument
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.StaticTypeVariance
import kotlin.reflect.typeOf

class Slots<A, B>
interface Converter<in Input, out Output>
interface ProjectedRows<T> : Iterable<Slots<in List<T>, out Array<T?>>>
interface LookupRows<T> : Map<String, T>, Iterable<T>

class ProjectedFields : KPojo {
    var rows: ProjectedRows<*>? = null
    var items: Iterable<*>? = null
    var array: Array<out String?>? = null
    var unknown: Array<*>? = null
    var bytes: ByteArray? = null
    var lookup: LookupRows<Int>? = null
    var converter: Converter<String, Int?>? = null
}

private val star = StaticTypeArgument(StaticTypeVariance.STAR)

/**
 * Projecting T away must leave the enclosing List and Array intact. The use-site
 * projections belong to Slots, while only each innermost T becomes a star.
 */
private fun verifyRows(info: StaticTypeInfo) {
    check(info.type.arguments == listOf(star))
    check(info.type.nullable)
    check(info.containerKind == StaticContainerKind.ITERABLE)
    val element = checkNotNull(info.elementType)
    check(element.key == "Slots")
    val input = StaticTypeRef("kotlin.collections.List", false, listOf(star))
    val output = StaticTypeRef("kotlin.Array", false, listOf(star))
    check(element.arguments == listOf(
        StaticTypeArgument(StaticTypeVariance.IN, input),
        StaticTypeArgument(StaticTypeVariance.OUT, output)
    )) { "Nested projections were ${element.arguments}" }
    // The container view must agree with the fully substituted parent.
    val parent = info.directSupertypes.single { it.key == "kotlin.collections.Iterable" }
    check(parent.arguments.single().type == element)
}

/** A star has no element type. A projected nullable argument does, even inside a nullable array. */
private fun verifyArrays(fields: Map<String, StaticTypeInfo>) {
    val unknown = fields.getValue("unknown")
    check(unknown.containerKind == StaticContainerKind.ARRAY && unknown.elementType == null)
    val array = fields.getValue("array")
    check(array.elementType == StaticTypeRef("kotlin.String", true))
    check(array.type.arguments.single() == StaticTypeArgument(StaticTypeVariance.OUT, array.elementType))
    val bytes = fields.getValue("bytes")
    check(bytes.containerKind == StaticContainerKind.PRIMITIVE_ARRAY)
    check(bytes.elementType == StaticTypeRef("kotlin.Byte", false))
}

/** Declaration variance describes the class and must never overwrite a use-site projection. */
private fun verifyOtherContainers(fields: Map<String, StaticTypeInfo>) {
    val converter = fields.getValue("converter")
    check(converter.declarationVariances == listOf(StaticTypeVariance.IN, StaticTypeVariance.OUT))
    check(converter.type.arguments.all { it.variance == StaticTypeVariance.INVARIANT })
    val items = fields.getValue("items")
    check(items.containerKind == StaticContainerKind.ITERABLE && items.elementType == null)
    val lookup = fields.getValue("lookup")
    check(lookup.containerKind == StaticContainerKind.MAP && lookup.elementType == null)
}

fun box(): String {
    val fields = ProjectedFields().__columns.associate { it.name to checkNotNull(it.typeInfo) { it.name } }
    verifyRows(fields.getValue("rows"))
    verifyArrays(fields)
    verifyOtherContainers(fields)
    val task = KronosAtomicQueryTask("SELECT rows", targetType = typeOf<ProjectedRows<*>?>())
    check(task.targetTypeInfo == fields.getValue("rows"))
    return "OK"
}
