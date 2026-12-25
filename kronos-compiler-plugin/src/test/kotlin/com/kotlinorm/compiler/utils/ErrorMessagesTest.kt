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

import kotlin.test.Test
import kotlin.test.assertEquals

class ErrorMessagesTest {
    @Test
    fun `cannotFindClassForProperty formats property and receiver`() {
        val msg = ErrorMessages.cannotFindClassForProperty("username", "String")
        assertEquals(
            "Cannot find class for property access: username. Receiver type: String. This usually means the property is accessed on a non-KPojo type.",
            msg
        )
    }

    @Test
    fun `cannotFindClassForProperty handles null receiver`() {
        val msg = ErrorMessages.cannotFindClassForProperty("username", null)
        assertEquals(
            "Cannot find class for property access: username. Receiver type: unknown. This usually means the property is accessed on a non-KPojo type.",
            msg
        )
    }

    @Test
    fun `kpojoNoNoArgConstructor formats fqName`() {
        val msg = ErrorMessages.kpojoNoNoArgConstructor("com.example.User")
        assertEquals(
            "KPojo class 'com.example.User' has no no-arg constructor and will be excluded from generated KPojo factories.",
            msg
        )
    }

    @Test
    fun `inaccessibleEnumMetadata explains the required visibility`() {
        assertEquals(
            "Required enum metadata for 'com.example.Status' cannot be generated because the enum or one of its containing " +
                "declarations is not public or internal.",
            ErrorMessages.inaccessibleEnumMetadata("com.example.Status")
        )
    }
}
