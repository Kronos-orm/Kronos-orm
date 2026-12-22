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

import com.kotlinorm.compiler.fir.utils.runtimeMetadataType
import com.kotlinorm.compiler.model.EntityPropertyMapping
import com.kotlinorm.compiler.model.columnTypeForClassifier
import com.kotlinorm.compiler.utils.AnnotationFqNames
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.PrimaryKeyAnnotationClassId
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.extractEnumValueArgumentInfo
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Resolve source field literals that are stable before declaration generation.
 * For @ColumnType(DECIMAL, 10, 2), the constructor binds 10 and 2 to length and scale.
 * A missing optional argument uses the annotation default. A supplied argument whose value
 * is not yet available invalidates the whole mapping, including its inferred column type.
 */
internal fun EntityProperty.resolveEntityField(
    session: FirSession,
    mapping: EntityPropertyMapping,
): EntityFieldMetadata? = declaration.resolveFieldMetadata(session, storageType, publicType, mapping)

/**
 * Infer SQL type from the actual stored value and determine relations from
 * the public property exposed to the DSL. Refuse partially resolved annotations.
 */
private fun FirProperty.resolveFieldMetadata(
    session: FirSession,
    storageType: ConeKotlinType,
    publicType: ConeKotlinType,
    mapped: EntityPropertyMapping,
): EntityFieldMetadata? {
    if (name in entityMetadataNames) return null
    val column = getAnnotationByClassId(EntityNamingSymbols.column, session)
    val columnName = column?.let { it.mappingName(session) ?: return null }
    val columnType = getAnnotationByClassId(FieldAnnotations.columnType, session)
    val primary = getAnnotationByClassId(PrimaryKeyAnnotationClassId, session)
    val date = getAnnotationByClassId(FieldAnnotations.dateFormat, session)
    val default = getAnnotationByClassId(FieldAnnotations.default, session)
    // An explicit annotation owns its entire type choice. Only an absent
    // annotation can delegate to inference from the actual backing field.
    val sqlType = columnType.resolveSqlType(session, storageType) ?: return null
    val primaryKey = primary.primaryKeyType(session) ?: return null
    return EntityFieldMetadata(
        property = this,
        valueType = storageType,
        isColumn = mapped.isColumn(publicType.representsKPojoRelation(session)),
        columnName = columnName?.takeIf { it.isNotEmpty() },
        columnNaming = if (column == null) EntityNaming.Inherit else column.resolveNaming(session) ?: return null,
        columnType = sqlType.name,
        length = sqlType.length,
        scale = sqlType.scale,
        primaryKey = primaryKey,
        dateFormat = date?.let { it.constantString(session, FieldAnnotations.pattern) ?: return null },
        defaultValue = default?.let { it.constantString(session, FieldAnnotations.value) ?: return null },
        nullable = getAnnotationByClassId(FieldAnnotations.nonNull, session) == null && primary == null,
        serialized = mapped.serialized,
        ignored = mapped.ignored,
    )
}

/** SQL dimensions belong to the same annotation as the type and must resolve together. */
private data class SqlColumnType(val name: String, val length: Int = 0, val scale: Int = 0)

/**
 * Infer the SQL type only for an unannotated property. Wait for Kotlin to
 * associate positional arguments with parameter names before reading the enum
 * or its optional dimensions, otherwise an unresolved type could be lost.
 */
private fun FirAnnotation?.resolveSqlType(session: FirSession, storageType: ConeKotlinType): SqlColumnType? {
    if (this == null) {
        val classifier = (storageType.runtimeMetadataType(session) as? ConeClassLikeType)?.lookupTag?.classId
        return SqlColumnType(columnTypeForClassifier(classifier?.asFqNameString()))
    }
    // Explicit dimensions are meaningful only after positional arguments have names.
    if (!hasResolvedArgumentMapping()) return null
    val name = findArgumentByName(FieldAnnotations.type)?.extractEnumValueArgumentInfo()?.enumEntryName ?: return null
    return SqlColumnType(
        name.asString(),
        optionalDimension(session, FieldAnnotations.length) ?: return null,
        optionalDimension(session, FieldAnnotations.scale) ?: return null,
    )
}

/** Preserve the first enabled primary-key policy in the order defined by Core. */
private fun FirAnnotation?.primaryKeyType(session: FirSession): String? {
    if (this == null) return "NOT"
    if (!hasResolvedArgumentMapping()) return null
    for ((name, key) in MappingAnnotations.primaryKeyOptions) {
        if (findArgumentByName(name) == null) continue
        if (constantBoolean(session, name) ?: return null) return key
    }
    return "DEFAULT"
}

/** Names from the Core mapping annotations, kept separate from Field constructor parameter names. */
private object FieldAnnotations {
    val type = Name.identifier("type")
    val pattern = Name.identifier("pattern")
    val value = Name.identifier("value")
    val length = Name.identifier("length")
    val scale = Name.identifier("scale")
    val columnType = ClassId.topLevel(AnnotationFqNames.ColumnType)
    val dateFormat = ClassId.topLevel(AnnotationFqNames.DateTimeFormat)
    val default = ClassId.topLevel(AnnotationFqNames.Default)
    val nonNull = ClassId.topLevel(AnnotationFqNames.NonNull)
}
