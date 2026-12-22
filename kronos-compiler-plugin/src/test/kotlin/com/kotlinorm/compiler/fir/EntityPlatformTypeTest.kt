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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.fir.utils.hasSameMetadataShape
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.ConeTypeProjection
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.StandardClassIds
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntityPlatformTypeTest {
    private val text = type(StandardClassIds.String)
    private val list = type(StandardClassIds.List, text)

    /** Only the outer question mark can be resolved by taking the nullable upper bound. */
    @Test
    fun matchingPlatformBounds() {
        assertTrue(list.hasSameMetadataShape(type(StandardClassIds.List, text, nullable = true)))
        assertFalse(list.hasSameMetadataShape(type(StandardClassIds.MutableList, text)))
        assertFalse(list.hasSameMetadataShape(type(StandardClassIds.List, type(StandardClassIds.Int))))
    }

    /** Do not erase the difference between List<String>, List<String?> and List<out String>. */
    @Test
    fun distinctArguments() {
        val optionalText = type(StandardClassIds.String, nullable = true)
        assertFalse(list.hasSameMetadataShape(type(StandardClassIds.List, optionalText)))
        assertFalse(list.hasSameMetadataShape(type(StandardClassIds.List, ConeKotlinTypeProjectionOut(text))))
    }

    private fun type(id: ClassId, argument: ConeTypeProjection? = null, nullable: Boolean = false) =
        id.constructClassLikeType(argument?.let { arrayOf(it) } ?: emptyArray(), nullable)
}
