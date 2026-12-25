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

/** Messages shared by entity metadata and factory generation. */
object ErrorMessages {
    fun cannotFindClassForProperty(propertyName: String, receiverType: String?) =
        "Cannot find class for property access: $propertyName. " +
        "Receiver type: ${receiverType ?: "unknown"}. " +
        "This usually means the property is accessed on a non-KPojo type."

    fun kpojoNoNoArgConstructor(fqName: Any?) =
        "KPojo class '$fqName' has no no-arg constructor and will be excluded from generated KPojo factories."

    fun inaccessibleEnumMetadata(fqName: Any?) =
        "Required enum metadata for '$fqName' cannot be generated because the enum or one of its containing " +
            "declarations is not public or internal."

    const val INACCESSIBLE_KPOJO_FACTORY =
        "Kronos cannot generate a factory for a private or otherwise inaccessible KPojo; " +
            "make the KPojo and its containing declarations public or internal"
}
