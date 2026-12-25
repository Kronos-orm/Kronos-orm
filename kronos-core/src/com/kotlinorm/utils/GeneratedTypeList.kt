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

package com.kotlinorm.utils

/**
 * Generated initializers call this factory in the consumer module, so it must be
 * accessible without requiring an opt-in on user entities.
 *
 * Snapshot one list in a compiler-generated descriptor shared by multiple entities.
 * Kotlin's vararg listOf can expose a writable array through List.set on the JVM.
 * A private copy behind AbstractList protects both the input and the published graph,
 * including nested generic arguments, without changing user-created StaticTypeInfo.
 */
fun <T> generatedTypeList(vararg values: T): List<T> =
    if (values.isEmpty()) emptyList() else GeneratedTypeList(values.copyOf())

/** Only indexed reads are exposed. Mutable arrays never leave this wrapper. */
private class GeneratedTypeList<T>(private val values: Array<out T>) : AbstractList<T>(), RandomAccess {
    override val size: Int get() = values.size
    override fun get(index: Int): T = values[index]
}
