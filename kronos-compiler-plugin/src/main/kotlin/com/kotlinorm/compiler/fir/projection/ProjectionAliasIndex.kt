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

import java.util.IdentityHashMap
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType

/** Alias literals can outlive their receiver in FIR. Index by lambda identity and spelling,
 * then choose the narrowest overlapping source range inside that lambda.
 */
internal class ProjectionAliasIndex {
    private val scopeIds = IdentityHashMap<FirAnonymousFunctionSymbol, Long>()
    private val types = mutableMapOf<Key, MutableMap<ProjectionAliasOccurrence, ConeKotlinType>>()

    private data class Key(val scopeId: Long, val alias: String)

    fun scopeId(symbol: FirAnonymousFunctionSymbol): Long =
        scopeIds.getOrPut(symbol) { scopeIds.size.toLong() + 1 }

    fun occurrence(scopeId: Long, source: KtSourceElement?): ProjectionAliasOccurrence? =
        source?.let { ProjectionAliasOccurrence(scopeId, it.startOffset, it.endOffset) }

    fun record(alias: String, occurrence: ProjectionAliasOccurrence, type: ConeKotlinType) {
        val entries = types.getOrPut(Key(occurrence.scopeId, alias)) { linkedMapOf() }
        entries.remove(occurrence)
        entries[occurrence] = type
    }

    fun lookup(alias: String, occurrence: ProjectionAliasOccurrence?): ConeKotlinType? {
        occurrence ?: return null
        return types[Key(occurrence.scopeId, alias)]?.entries
            ?.asSequence()
            ?.filter { it.key.overlaps(occurrence) }
            ?.minByOrNull { it.key.rangeSize }
            ?.value
    }
}
