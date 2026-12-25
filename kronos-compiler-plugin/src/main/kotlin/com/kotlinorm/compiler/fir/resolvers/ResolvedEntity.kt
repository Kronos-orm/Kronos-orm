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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.model.MappingAction
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.utils.hasBackingField
import org.jetbrains.kotlin.fir.symbols.SymbolInternals

/**
 * Inputs shared by the generated members of one resolved entity, discarded after its
 * class check. A local property can be hydrated through its backing field. An inherited
 * column contributes SQL metadata, but its private storage belongs to the parent.
 *
 * Resolve inherited types once for __columns and all four strategies. Keep that lookup
 * lazy so an unresolved parent never prevents a local strategy or getter from being built.
 * Never share FIR expressions between members, only their source declarations and types.
 */
internal class ResolvedEntity(val declaration: FirClass, val session: FirSession) {
    val owner get() = declaration.symbol
    val localProperties = declaration.declaredEntityProperties()
    private val storage = localProperties.filter { it.hasBackingField }
    val dynamicFields by lazy(LazyThreadSafetyMode.NONE) {
        storage.takeIf { fields -> fields.all { it.hasKnownStorage() } }
    }
    // A singleton's const val is readable but can be inlined at use sites.
    // Even a direct storage write cannot update those already inlined values.
    val writableFields by lazy(LazyThreadSafetyMode.NONE) { dynamicFields?.filterNot { it.status.isConst } }
    val exportFields by lazy(LazyThreadSafetyMode.NONE) { mappedFields(MappingAction.TO_MAP)?.map { it.property } }
    val hydrationFields by lazy(LazyThreadSafetyMode.NONE) { mappedFields(MappingAction.FROM_MAP) }
    val naming by lazy(LazyThreadSafetyMode.NONE) { declaration.resolveEntityNaming(session) }
    val table by lazy(LazyThreadSafetyMode.NONE) { declaration.resolvedEntityTableName(session) }
    val properties by lazy(LazyThreadSafetyMode.NONE) { declaration.completeEntityProperties(session) }

    /**
     * Select fields before building any FIR statements. An ignored field need not have a
     * resolved storage type, but an unresolved inclusion rule makes the entire direction
     * uncertain. The raw reader and the codec reader use the very same ordered field list.
     */
    private fun mappedFields(action: MappingAction): List<MappedEntityField>? {
        val result = mutableListOf<MappedEntityField>()
        for (field in storage) {
            if (action == MappingAction.FROM_MAP && field.status.isConst) continue
            val mapping = field.resolvedEntityMapping(session) ?: return null
            if (mapping.ignores(action)) continue
            // Checking storage after the ignore rule keeps unrelated directions independent.
            if (!field.hasKnownStorage()) return null
            result += MappedEntityField(field, mapping.serialized)
        }
        return result
    }
}

/** Serialization applies to safe hydration only. A raw map already carries Kotlin values. */
internal data class MappedEntityField(val property: FirProperty, val serialized: Boolean)

/** Direct field access depends only on physical storage, even if the public getter resolves later. */
@OptIn(SymbolInternals::class)
private fun FirProperty.hasKnownStorage(): Boolean =
    symbol.backingFieldSymbol != null && resolvedEntityStorageType() != null
