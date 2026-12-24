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

import com.kotlinorm.compiler.fir.utils.isSelectableType
import com.kotlinorm.compiler.fir.utils.selectedTypeArgumentOrNull
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.StandardClassIds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueryTypeUtilsTest {
    private val row = StandardClassIds.Int.constructClassLikeType(emptyArray(), false)
    private val result = StandardClassIds.String.constructClassLikeType(emptyArray(), true)

    @Test
    fun projectionOverridesSourceAndPreservesNullableType() {
        for (id in listOf(SelectClauseClassId, JoinedSelectQueryClassId)) {
            assertTrue(id.isSelectableType())
            val query = id.constructClassLikeType(arrayOf(row, ConeKotlinTypeProjectionOut(result)), false)
            assertEquals(result, query.selectedTypeArgumentOrNull())
        }
    }

    @Test
    fun pagesAndUnionsHaveNoSeparateSourceType() {
        for (id in listOf(CursorPageQueryClassId, OffsetPageQueryClassId, KSelectableClassId, UnionClauseClassId)) {
            assertTrue(id.isSelectableType())
            val query = id.constructClassLikeType(arrayOf(result), false)
            assertEquals(result, query.selectedTypeArgumentOrNull())
            assertNull(id.constructClassLikeType(arrayOf(ConeStarProjection), false).selectedTypeArgumentOrNull())
        }
    }

    @Test
    fun joinSourceIndexAppliesOnlyToJoins() {
        val join = JoinSourceClassId.constructClassLikeType(arrayOf(row, result), false)
        assertEquals(row, join.selectedTypeArgumentOrNull())
        assertEquals(result, join.selectedTypeArgumentOrNull(1))
        assertNull(join.selectedTypeArgumentOrNull(2))
        assertNull(result.selectedTypeArgumentOrNull())
    }

    @Test
    fun filteredEntityRemainsAFullRowSource() {
        for (id in listOf(FilteredRowsClassId, FilteredQueryClassId)) {
            assertTrue(id.isSelectableType())
            assertEquals(row, id.constructClassLikeType(arrayOf(row), false).selectedTypeArgumentOrNull(1))
        }
    }
}
