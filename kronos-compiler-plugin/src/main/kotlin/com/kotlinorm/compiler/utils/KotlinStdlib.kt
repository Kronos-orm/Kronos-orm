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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.util.OperatorNameConventions

/** Keep session-independent IDs only. Resolve symbols in the active FIR session or IR context. */
internal object KotlinStdlib {
    val root = FqName("kotlin")
    val text = FqName("kotlin.text")
    val collections = FqName("kotlin.collections")
    val ranges = FqName("kotlin.ranges")
    val rangePackages = setOf(root, ranges)
    val applyFunction = CallableId(root, Name.identifier("apply"))
    val alsoFunction = CallableId(root, Name.identifier("also"))
    val letFunction = CallableId(root, Name.identifier("let"))
    val runFunction = CallableId(root, Name.identifier("run"))
    val withFunction = CallableId(root, Name.identifier("with"))
    val stringLength = CallableId(StandardClassIds.String, Name.identifier("length"))
    val booleanNot = CallableId(StandardClassIds.Boolean, OperatorNameConventions.NOT)
    val iterable = ClassId.topLevel(collections.child(Name.identifier("Iterable")))
    val unaryFunction = ClassId.topLevel(FqName("kotlin.Function1"))
    val binaryFunction = ClassId.topLevel(FqName("kotlin.Function2"))
    val typeOf = CallableId(FqName("kotlin.reflect"), Name.identifier("typeOf"))
    val to = CallableId(root, Name.identifier("to"))
    val mapContainsKey = Name.identifier("containsKey")
    val mapPut = Name.identifier("put")
    val listOfFunction = CallableId(collections, Name.identifier("listOf"))
    val mutableListOf = CallableId(collections, Name.identifier("mutableListOf"))
    val mutableMapOf = CallableId(collections, Name.identifier("mutableMapOf"))
    val arrayOfFunction = CallableId(root, Name.identifier("arrayOf"))
    // Tuple membership depends on positional order. A set can supply projection
    // fields but would collapse equal elements in a tuple comparison.
    val tupleFactories = setOf(arrayOfFunction, listOfFunction, mutableListOf)
    val collectionFactories = tupleFactories + CallableId(collections, Name.identifier("setOf"))
    val array = StandardClassIds.Array
    /** Kotlin collection membership distinguishes object, primitive and unsigned array types. */
    val arrayTypes = setOf(
        "BooleanArray", "ByteArray", "CharArray", "DoubleArray", "FloatArray", "IntArray", "LongArray",
        "ShortArray", "UByteArray", "UIntArray", "ULongArray", "UShortArray"
    ).mapTo(mutableSetOf(array)) { ClassId.topLevel(root.child(Name.identifier(it))) }
}
