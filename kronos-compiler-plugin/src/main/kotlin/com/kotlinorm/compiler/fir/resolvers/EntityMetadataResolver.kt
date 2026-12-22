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

import com.kotlinorm.compiler.utils.MappingAnnotations
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.getAnnotationsByClassId
import org.jetbrains.kotlin.fir.declarations.toAnnotationClassIdSafe
import org.jetbrains.kotlin.fir.expressions.FirAnnotation

/** A complete @TableIndex. Column order is significant for compound indexes. */
internal data class EntityIndex(
    val name: String,
    val columns: List<String>,
    val type: String,
    val method: String,
    val concurrently: Boolean,
)

/** A null name requests the resolved table convention. A missing EntityTableName means resolution is pending. */
internal data class EntityTableName(val name: String?)

private object TableNameKey : FirDeclarationDataKey()
private object IndexesKey : FirDeclarationDataKey()
internal var FirClass.entityTableName: EntityTableName? by FirDeclarationDataRegistry.data(TableNameKey)
    private set
internal var FirClass.entityIndexes: List<EntityIndex>? by FirDeclarationDataRegistry.data(IndexesKey)
    private set

/** Publish the two independent results for generated classes that need metadata from their source. */
internal fun FirClass.captureEntityTable(session: FirSession) {
    entityTableName = resolvedEntityTableName(session)
    entityIndexes = resolvedEntityIndexes(session)
}

/** For @Table("users"), fields and strategies can bind "users" before index arguments resolve. */
internal fun FirClass.resolvedEntityTableName(session: FirSession): EntityTableName? {
    entityTableName?.let { return it }
    if (annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
    val table = getAnnotationByClassId(MappingAnnotations.table, session) ?: return EntityTableName(null)
    val name = table.mappingName(session) ?: return null
    return EntityTableName(name.takeIf { it.isNotEmpty() })
}

/** Preserve all repeatable indexes or defer the whole list. A table name is not an index input. */
internal fun FirClass.resolvedEntityIndexes(session: FirSession): List<EntityIndex>? {
    entityIndexes?.let { return it }
    if (annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
    return getAnnotationsByClassId(MappingAnnotations.tableIndex, session).map { it.readIndex(session) ?: return null }
}

/**
 * Resolve the ordered columns and options of a single index. Wait for positional
 * arguments to be bound before treating an absent option as a default.
 */
private fun FirAnnotation.readIndex(session: FirSession): EntityIndex? {
    if (!hasResolvedArgumentMapping()) return null
    val args = MappingAnnotations
    return EntityIndex(
        name = constantString(session, args.name) ?: return null,
        columns = constantStrings(session, args.indexColumns) ?: return null,
        type = if (findArgumentByName(args.indexType) == null) ""
            else constantString(session, args.indexType) ?: return null,
        method = if (findArgumentByName(args.indexMethod) == null) ""
            else constantString(session, args.indexMethod) ?: return null,
        concurrently = if (findArgumentByName(args.indexConcurrently) == null) false
            else constantBoolean(session, args.indexConcurrently) ?: return null,
    )
}
