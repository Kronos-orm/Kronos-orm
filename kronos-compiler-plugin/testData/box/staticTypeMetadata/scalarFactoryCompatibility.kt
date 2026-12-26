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

// Verify that missing and incompatible scalar factories still emit the complete nullable type graph.
package scalarcompatibility

import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.StaticTypeVariance

// Each alternative changes one part of the Core factory contract. An accidental call must fail.
internal fun factoryArity(key: String, optional: Boolean): StaticTypeInfo = error("old arity")
internal fun String.factoryReceiver(optional: Boolean, marker: Boolean): StaticTypeInfo = error("receiver")
internal fun <T> factoryGeneric(key: String, optional: Boolean, marker: Boolean): StaticTypeInfo = error("generic")
internal suspend fun factorySuspend(key: String, optional: Boolean, marker: Boolean): StaticTypeInfo = error("suspend")
internal fun factoryResult(key: String, optional: Boolean, marker: Boolean): StaticTypeInfo? = error("wrong result")
internal fun factoryKey(key: Int, optional: Boolean, marker: Boolean): StaticTypeInfo = error("wrong key")
internal fun factoryNullable(key: String, optional: Boolean?, marker: Boolean): StaticTypeInfo = error("nullable flag")
internal fun factoryMarker(key: String, optional: Boolean, marker: Int): StaticTypeInfo = error("wrong marker")

// The fixture replaces these bodies using each method's actual IR parameter type.
private fun readDescriptorCurrent(value: Long?): StaticTypeInfo = error("current")
private fun readDescriptorMissing(value: Long?): StaticTypeInfo = error("missing")
private fun readDescriptorOverloaded(value: Long?): StaticTypeInfo = error("overloaded")
private fun readDescriptorArity(value: Long?): StaticTypeInfo = error("arity")
private fun readDescriptorReceiver(value: Long?): StaticTypeInfo = error("receiver")
private fun readDescriptorGeneric(value: Long?): StaticTypeInfo = error("generic")
private fun readDescriptorSuspend(value: Long?): StaticTypeInfo = error("suspend")
private fun readDescriptorResult(value: Long?): StaticTypeInfo = error("result")
private fun readDescriptorKey(value: Long?): StaticTypeInfo = error("key")
private fun readDescriptorNullable(value: Long?): StaticTypeInfo = error("nullable")
private fun readDescriptorMarker(value: Long?): StaticTypeInfo = error("marker")

fun box(): String {
    val expected = readDescriptorCurrent(null)
    if (expected.type != StaticTypeRef("kotlin.Long", true)) return "Fail: nullable root was ${expected.type}"
    val comparable = expected.directSupertypes.single { it.key == "kotlin.Comparable" }
    val self = comparable.arguments.single()
    if (self.type != StaticTypeRef("kotlin.Long", false) || self.variance != StaticTypeVariance.INVARIANT) {
        return "Fail: expected a non-null invariant Comparable argument, got $self"
    }
    val alternatives = listOf(
        readDescriptorMissing(null), readDescriptorOverloaded(1L), readDescriptorArity(null),
        readDescriptorReceiver(2L), readDescriptorGeneric(null), readDescriptorSuspend(3L),
        readDescriptorResult(null), readDescriptorKey(4L), readDescriptorNullable(null), readDescriptorMarker(5L)
    )
    for ((index, actual) in alternatives.withIndex()) {
        if (actual != expected || actual === expected) return "Fail: fallback $index produced $actual for $expected"
    }
    return "OK"
}
