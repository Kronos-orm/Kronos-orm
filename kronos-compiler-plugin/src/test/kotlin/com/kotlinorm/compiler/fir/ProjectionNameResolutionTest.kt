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

import com.kotlinorm.compiler.fir.projection.KronosProjectionField
import com.kotlinorm.compiler.fir.projection.mangleProjectionName
import com.kotlinorm.compiler.fir.projection.withUniqueProjectionNames
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionIn
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.ConeClassLikeTypeImpl
import org.jetbrains.kotlin.fir.types.ConeTypeProjection
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.toLookupTag
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import kotlin.test.Test
import kotlin.test.assertEquals


class ProjectionNameResolutionTest {
    @Test
    fun `suffixes duplicate requested names around reserved output names`() {
        val fields = listOf(
            field("id"),
            field("id"),
            field("id_1"),
            field("id"),
        )

        val resolved = fields.withUniqueProjectionNames()

        assertEquals(listOf("id", "id_2", "id_1", "id_3"), resolved.map { it.name.asString() })
        assertEquals(listOf("property:id", "property:id:output:id_2", "property:id_1", "property:id:output:id_3"), resolved.map { it.signature })
    }

    /**
     * The generated class carries these generic arguments across module boundaries.
     * A star, an explicit projection and a nullable container cannot share accessors.
     */
    @Test
    fun `generic projection identity includes variance and container nullability`() {
        val value = field("value")
        val item = value.type
        val arguments = listOf<ConeTypeProjection>(
            item, ConeStarProjection, ConeKotlinTypeProjectionOut(item), ConeKotlinTypeProjectionIn(item)
        )
        // Array permits both use-site variances without conflicting with declaration-site variance.
        val ids = arguments.flatMap { argument ->
            listOf(true, false).map { nullable ->
                val type = StandardClassIds.Array.constructClassLikeType(arrayOf(argument), nullable)
                mangleProjectionName(item, listOf(value.copy(type = type)), null)
            }
        }
        assertEquals(8, ids.distinct().size)
    }

    @Test
    fun `provisional aliases identify their expression without depending on a session`() {
        val fields = listOf(field("metric"))
        val source = fields.single().type
        val count = mangleProjectionName(source, fields, "count()")
        val rank = mangleProjectionName(source, fields, "rowNumber()")
        assertEquals(count, mangleProjectionName(source, fields, StringBuilder("count()")))
        assertEquals(3, setOf(count, rank, mangleProjectionName(source, fields, null)).size)
    }

    private fun field(name: String): KronosProjectionField = KronosProjectionField(
        name = Name.identifier(name),
        requestedName = Name.identifier(name),
        type = ConeClassLikeTypeImpl(StandardClassIds.Int.toLookupTag(), ConeTypeProjection.EMPTY_ARRAY, false),
        source = null,
        signature = "property:$name",
    )
}
