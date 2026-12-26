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

// Compare FIR and IR descriptors for real projected arguments and inherited container types.
package phaseagreement

import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeArgument
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.StaticTypeVariance

class Channel<in Input, out Output>
class PairSlot<A, B>
interface NestedRows<K, V> : Iterable<PairSlot<K, Array<V>>>
interface DualView<T> : Iterable<T>, Map<String, T>
enum class Direction { UP, DOWN }

// The FIR checker derives a descriptor from the declared parameter type of each method.
class BoundedMetadata {
    fun projected(value: PairSlot<in String?, out Direction>?): StaticTypeInfo = error("FIR projected")
    fun variance(value: Channel<Long, *>?): StaticTypeInfo = error("FIR variance")
    fun nested(value: NestedRows<Int, String?>?): StaticTypeInfo = error("FIR nested")
    fun map(value: DualView<Direction>?): StaticTypeInfo = error("FIR map")
    fun enumValue(value: Direction?): StaticTypeInfo = error("FIR enum")
    fun array(value: Array<*>?): StaticTypeInfo = error("FIR array")
    fun bytes(value: ByteArray?): StaticTypeInfo = error("FIR bytes")
    fun flag(value: Boolean?): StaticTypeInfo = error("FIR flag")
    fun letter(value: Char?): StaticTypeInfo = error("FIR letter")
    fun text(value: String?): StaticTypeInfo = error("FIR text")
}

// These top-level functions receive IR expressions generated independently from the same signatures.
private fun readIrProjected(value: PairSlot<in String?, out Direction>?): StaticTypeInfo = error("IR projected")
private fun readIrVariance(value: Channel<Long, *>?): StaticTypeInfo = error("IR variance")
private fun readIrNested(value: NestedRows<Int, String?>?): StaticTypeInfo = error("IR nested")
private fun readIrMap(value: DualView<Direction>?): StaticTypeInfo = error("IR map")
private fun readIrEnum(value: Direction?): StaticTypeInfo = error("IR enum")
private fun readIrArray(value: Array<*>?): StaticTypeInfo = error("IR array")
private fun readIrBytes(value: ByteArray?): StaticTypeInfo = error("IR bytes")
private fun readIrFlag(value: Boolean?): StaticTypeInfo = error("IR flag")
private fun readIrLetter(value: Char?): StaticTypeInfo = error("IR letter")
private fun readIrText(value: String?): StaticTypeInfo = error("IR text")

/** The JVM may add platform parents. The declaration and container contracts must still agree. */
private fun agree(fir: StaticTypeInfo, ir: StaticTypeInfo): StaticTypeInfo {
    check(fir.type == ir.type && fir.type.nullable) { "$fir vs $ir" }
    check(fir.declarationVariances == ir.declarationVariances) { "$fir vs $ir" }
    check(fir.containerKind == ir.containerKind && fir.elementType == ir.elementType) { "$fir vs $ir" }
    check(fir.enumKey == ir.enumKey && fir.isKPojo == ir.isKPojo) { "$fir vs $ir" }
    return fir
}

private fun verifyArguments(metadata: BoundedMetadata) {
    val projected = agree(metadata.projected(null), readIrProjected(null))
    check(projected.type.arguments == listOf(
        StaticTypeArgument(StaticTypeVariance.IN, StaticTypeRef("kotlin.String", true)),
        StaticTypeArgument(StaticTypeVariance.OUT, StaticTypeRef("phaseagreement.Direction", false))
    )) { projected }
    val channel = agree(metadata.variance(null), readIrVariance(null))
    check(channel.declarationVariances == listOf(StaticTypeVariance.IN, StaticTypeVariance.OUT))
    check(channel.type.arguments.last() == StaticTypeArgument(StaticTypeVariance.STAR))
    val rows = agree(metadata.nested(null), readIrNested(null))
    check(rows.containerKind == StaticContainerKind.ITERABLE)
    val item = checkNotNull(rows.elementType)
    check(item.key == "phaseagreement.PairSlot")
    check(item.arguments.first().type == StaticTypeRef("kotlin.Int", false))
    val array = checkNotNull(item.arguments.last().type)
    check(array.key == "kotlin.Array" && array.arguments.single().type == StaticTypeRef("kotlin.String", true))
}

fun box(): String {
    val metadata = BoundedMetadata()
    verifyArguments(metadata)
    val map = agree(metadata.map(null), readIrMap(null))
    check(map.containerKind == StaticContainerKind.MAP && map.elementType == null)
    val array = agree(metadata.array(null), readIrArray(null))
    check(array.containerKind == StaticContainerKind.ARRAY && array.elementType == null)
    val bytes = agree(metadata.bytes(null), readIrBytes(null))
    check(bytes.containerKind == StaticContainerKind.PRIMITIVE_ARRAY && bytes.elementType == StaticTypeRef("kotlin.Byte", false))
    val direction = agree(metadata.enumValue(null), readIrEnum(null))
    check(direction.enumKey == "phaseagreement.Direction")
    val scalars = listOf(
        agree(metadata.flag(null), readIrFlag(null)), agree(metadata.letter(null), readIrLetter(null)),
        agree(metadata.text(null), readIrText(null))
    )
    val keys = scalars.map { it.type.key }
    if (keys != listOf("kotlin.Boolean", "kotlin.Char", "kotlin.String")) return "Fail: scalar keys were $keys"
    return "OK"
}
