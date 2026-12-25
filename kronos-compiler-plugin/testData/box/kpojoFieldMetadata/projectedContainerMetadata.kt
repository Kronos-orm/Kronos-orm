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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class, ExperimentalUnsignedTypes::class)

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeArgument
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeVariance
import kotlin.reflect.typeOf

interface Transfer<A, B>
interface NestedBatch<T> : Transfer<MutableList<in List<T>>, MutableList<out List<T>>>, Iterable<List<T>>

class ProjectedContainers : KPojo {
    var batch: NestedBatch<*>? = null
    var unsigned: UIntArray? = null
    var array: Array<*>? = null
}

/**
 * A star belongs to T inside List<T>. Rebuilding the enclosing type must
 * preserve the distinct in and out projections of the two MutableLists.
 */
private fun verifyTransfer(batch: StaticTypeInfo) {
    val transfer = batch.directSupertypes.single { it.key == "Transfer" }
    val (input, output) = transfer.arguments.map { checkNotNull(it.type).arguments.single() }
    check(input.variance == StaticTypeVariance.IN)
    check(output.variance == StaticTypeVariance.OUT)
    // Both projections still refer to the same star-projected list element.
    check(input.type == batch.elementType)
    check(output.type == batch.elementType)
}

/**
 * Check three independent container paths. An unknown array element is absent,
 * while a starred nested argument still leaves a concrete List<*> element.
 */
fun box(): String {
    val columns = ProjectedContainers().__columns.associateBy { it.name }
    val batch = checkNotNull(columns.getValue("batch").typeInfo)
    check(batch.containerKind == StaticContainerKind.ITERABLE)
    val element = checkNotNull(batch.elementType)
    check(element.key == "kotlin.collections.List")
    check(element.arguments == listOf(StaticTypeArgument(StaticTypeVariance.STAR)))
    verifyTransfer(batch)

    // Unsigned arrays obtain their concrete element from the compiler's primitive array table.
    val unsigned = checkNotNull(columns.getValue("unsigned").typeInfo)
    check(unsigned.containerKind == StaticContainerKind.PRIMITIVE_ARRAY)
    check(unsigned.elementType?.key == "kotlin.UInt")
    val array = columns.getValue("array")
    check(array.kType == typeOf<Array<*>?>())
    check(array.typeInfo?.containerKind == StaticContainerKind.ARRAY)
    check(array.typeInfo?.elementType == null)
    return "OK"
}
