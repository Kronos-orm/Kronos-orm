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

package com.kotlinorm.compiler.fir.projection

import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Carries the generated top-level projection class shape for one refined select call.
 */
data class KronosProjectionModel(
    val classId: ClassId,
    val name: Name,
    val symbol: FirRegularClassSymbol,
    val contextClassId: ClassId,
    val contextName: Name,
    val contextSymbol: FirRegularClassSymbol,
    val sourceType: ConeKotlinType,
    val fields: List<KronosProjectionField>,
    val contextFields: List<KronosProjectionField>,
    val shadowedSourceNames: Set<Name>,
    val anchor: KtSourceElement,
    val sourceDeclaration: KtSourceElement,
    /** Own the generated class at the query declaration, even when another file reads it first. */
    val queryFile: FirFileSymbol,
    // Hydration-only properties must not change SQL projection arity or user-visible aliases.
    val cascadeKeys: Map<Name, List<KronosProjectionField>> = emptyMap(),
) {
    /**
     * Return the properties the generated class must store during row hydration.
     * A cascade can require keys alongside its visible relation. Add each missing
     * key next to that relation, without duplicating visible or previously added fields.
     */
    fun storageFields(classId: ClassId): List<KronosProjectionField> {
        val selected = when (classId) {
            this.classId -> fields
            contextClassId -> contextFields
            else -> error("Unknown projection class $classId")
        }
        if (cascadeKeys.isEmpty()) return selected
        // Reserve every visible name before inserting any hidden key.
        val visible = selected.mapTo(mutableSetOf()) { it.name }
        return buildList {
            for (field in selected) {
                add(field)
                for (key in cascadeKeys[field.name].orEmpty()) {
                    if (visible.add(key.name)) add(key)
                }
            }
        }
    }
}

/**
 * Describes one generated projection field and its resolved Kotlin type.
 */
data class KronosProjectionField(
    val name: Name,
    val type: ConeKotlinType,
    val source: KtSourceElement?,
    val sourceName: Name = name,
    /** The concrete KPojo class that owns [sourceName], when the field comes from a JOIN source. */
    val sourceClassId: ClassId? = null,
    /** The output name requested in source before deterministic collision suffixes are assigned. */
    val requestedName: Name = name,
    val signature: String = name.asString(),
    /** Whether this field directly reads the source property whose name is in [sourceName]. */
    val isSourceAlias: Boolean = false,
    /** Decode this field using the serializer of its exact source property. */
    val serialized: Boolean = false,
    /** Identifies the exact alias expression within its containing projection lambda. */
    val aliasOccurrence: ProjectionAliasOccurrence? = null,
    /** A root property enumerated for the source scope, before explicit outputs replace it. */
    val sourceMember: Boolean = false,
)

data class ProjectionAliasOccurrence(
    val scopeId: Long,
    val startOffset: Int,
    val endOffset: Int,
) {
    fun overlaps(other: ProjectionAliasOccurrence): Boolean =
        scopeId == other.scopeId && startOffset < other.endOffset && other.startOffset < endOffset

    val rangeSize: Int
        get() = endOffset - startOffset
}
