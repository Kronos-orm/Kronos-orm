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

package metadatatest

import com.kotlinorm.utils.StaticContainerKind
import com.kotlinorm.utils.StaticTypeInfo

class BoundedMetadata<A : Iterable<String?>, B : A, C : Map<String, Int>> {
    fun sequence(value: B): StaticTypeInfo = error("Missing transitive bound")
    fun mapping(value: C): StaticTypeInfo = error("Missing map bound")
    fun <A : Comparable<A>> recursive(value: A): StaticTypeInfo = error("Missing recursive bound")
}

/**
 * The declared key must survive substitution at the call site. A self-referential
 * bound should contain exactly one reference to the method parameter, never expand forever.
 */
fun box(): String {
    val metadata = BoundedMetadata<Iterable<String?>, List<String?>, Map<String, Int>>()
    val sequence = metadata.sequence(listOf(null))
    check(sequence.containerKind == StaticContainerKind.ITERABLE)
    check(sequence.type.key == "type-parameter:metadatatest.BoundedMetadata:B:1")
    check(sequence.directSupertypes.single().key == "type-parameter:metadatatest.BoundedMetadata:A:0")
    check(sequence.elementType?.key == "kotlin.String" && sequence.elementType?.nullable == true)
    val mapping = metadata.mapping(emptyMap())
    check(mapping.containerKind == StaticContainerKind.MAP && mapping.elementType == null)
    // A shadows the class parameter of the same name.
    val recursive = metadata.recursive("key")
    check(recursive.type.key == "type-parameter:metadatatest.BoundedMetadata.recursive:A:0")
    check(recursive.directSupertypes.single().arguments.single().type?.key == recursive.type.key)
    return "OK"
}
