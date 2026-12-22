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

import com.kotlinorm.annotations.InternalKronosApi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(InternalKronosApi::class)
class GeneratedTypeListTest {
    /** A descriptor list is a structural value and cannot expose a mutable backing array. */
    @Test
    fun snapshotsDescriptorArguments() {
        val source = arrayOf(StaticTypeVariance.OUT, StaticTypeVariance.IN)
        val values = generatedTypeList(*source)
        source[0] = StaticTypeVariance.STAR
        assertEquals(listOf(StaticTypeVariance.OUT, StaticTypeVariance.IN), values)
        assertFalse(values is MutableList<*>)
        assertFalse(generatedTypeList(StaticTypeVariance.STAR) is MutableList<*>)
        assertEquals(emptyList(), generatedTypeList<StaticTypeVariance>())
    }
}
