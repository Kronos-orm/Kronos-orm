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

import com.kotlinorm.compiler.model.EntityPropertyMapping
import com.kotlinorm.compiler.model.columnTypeForClassifier
import com.kotlinorm.compiler.utils.AnnotationFqNames
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.PrimaryKeyAnnotationClassId
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.extractEnumValueArgumentInfo
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/** Literal metadata needed to construct a runtime Field without re-reading annotations in IR. */
internal data class ResolvedEntityField(
    val property: FirProperty,
    val valueType: ConeKotlinType,
    val isColumn: Boolean,
    val columnName: String?,
    val columnType: String,
    val length: Int,
    val scale: Int,
    val primaryKey: String,
    val dateFormat: String?,
    val defaultValue: String?,
    val nullable: Boolean,
    val serialized: Boolean,
    val ignored: Set<String>,
)

/**
 * Resolve source field literals that are stable before declaration generation.
 * For @ColumnType(DECIMAL, 10, 2), the constructor binds 10 and 2 to length and scale.
 * A missing optional argument uses the annotation default. A supplied argument whose value
 * is not yet available invalidates the whole mapping, including its inferred column type.
 */
internal fun EntityProperty.resolveEntityField(
    session: FirSession,
    mapping: EntityPropertyMapping,
): ResolvedEntityField? = declaration.resolveFieldMetadata(session, storageType, publicType, mapping)

/**
 * Infer SQL type from the actual stored value and determine relations from
 * the public property exposed to the DSL. Refuse partially resolved annotations.
 */
private fun FirProperty.resolveFieldMetadata(
    session: FirSession,
    storageType: ConeKotlinType,
    publicType: ConeKotlinType,
    mapped: EntityPropertyMapping,
): ResolvedEntityField? {
    if (name in entityMetadataNames) return null
    val column = getAnnotationByClassId(FieldAnnotations.column, session)
    val columnType = getAnnotationByClassId(FieldAnnotations.columnType, session)
    val primary = getAnnotationByClassId(PrimaryKeyAnnotationClassId, session)
    val date = getAnnotationByClassId(FieldAnnotations.dateFormat, session)
    val default = getAnnotationByClassId(FieldAnnotations.default, session)
    // An unresolved positional argument must not be treated as an omitted default.
    if (primary != null && !primary.hasResolvedArgumentMapping()) return null
    if (columnType != null && !columnType.hasResolvedArgumentMapping()) return null
    val primaryKey = if (primary == null) "NOT" else primary.primaryKeyType(session) ?: return null
    val explicitType = columnType?.findArgumentByName(FieldAnnotations.type)
        ?.extractEnumValueArgumentInfo()?.enumEntryName?.asString()
    if (columnType != null && explicitType == null) return null
    val classifier = (storageType.fullyExpandedType(session) as? ConeClassLikeType)?.lookupTag?.classId
    return ResolvedEntityField(
        property = this,
        valueType = storageType,
        isColumn = mapped.isColumn(publicType.representsKPojoRelation(session)),
        columnName = column?.let { it.constantString(session, MappingAnnotations.name) ?: return null },
        columnType = explicitType ?: columnTypeForClassifier(classifier?.asFqNameString()),
        length = columnType.optionalDimension(session, FieldAnnotations.length) ?: return null,
        scale = columnType.optionalDimension(session, FieldAnnotations.scale) ?: return null,
        primaryKey = primaryKey,
        dateFormat = date?.let { it.constantString(session, FieldAnnotations.pattern) ?: return null },
        defaultValue = default?.let { it.constantString(session, FieldAnnotations.value) ?: return null },
        nullable = getAnnotationByClassId(FieldAnnotations.nonNull, session) == null && primary == null,
        serialized = mapped.serialized,
        ignored = mapped.ignored,
    )
}

/** Preserve the first enabled primary-key policy in the order defined by Core. */
private fun FirAnnotation.primaryKeyType(session: FirSession): String? {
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
    val column = ClassId.topLevel(AnnotationFqNames.Column)
    val columnType = ClassId.topLevel(AnnotationFqNames.ColumnType)
    val dateFormat = ClassId.topLevel(AnnotationFqNames.DateTimeFormat)
    val default = ClassId.topLevel(AnnotationFqNames.Default)
    val nonNull = ClassId.topLevel(AnnotationFqNames.NonNull)
}
