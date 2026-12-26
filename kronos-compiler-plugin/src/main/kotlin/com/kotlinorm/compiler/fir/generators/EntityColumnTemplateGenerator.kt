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

@file:OptIn(DirectDeclarationsAccess::class, SymbolInternals::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.EntityFieldMetadata
import com.kotlinorm.compiler.fir.resolvers.EntityNaming
import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.resolvers.containsLocalEntityClassifier
import com.kotlinorm.compiler.fir.utils.isConcreteRuntimeType
import com.kotlinorm.compiler.utils.FieldClassId
import com.kotlinorm.compiler.utils.GeneratedColumnTemplateId
import com.kotlinorm.compiler.utils.GeneratedRelationTypeId
import com.kotlinorm.compiler.utils.GeneratedRelationTypesId
import com.kotlinorm.compiler.utils.NewColumnsFromRelationsName
import com.kotlinorm.compiler.utils.NewColumnsName
import com.kotlinorm.compiler.utils.NewColumnsWithRelationsName
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.ClassIdBasedLocality

/**
 * Emit a private template once and initialize each row with template.newColumns().
 * A single observable field requires the entire eager list: mixing the two paths
 * could reorder custom naming calls across fields or defer a constructor failure.
 */
internal fun ResolvedEntity.generatedColumnList(
    fields: List<EntityFieldMetadata>,
    descriptors: EntityTypeDescriptors,
): FirExpression? {
    val names = templateNames(fields) ?: return null
    val templateClass = session.symbolProvider.getClassLikeSymbolByClassId(GeneratedColumnTemplateId)
        as? FirRegularClassSymbol ?: return null
    val relations = fields.filterNot { it.isColumn }
    val methods = templateClass.fir.declarations.filterIsInstance<FirNamedFunction>()
    val deferred = if (relations.isEmpty()) null else methods.singleOrNull {
        it.name == NewColumnsFromRelationsName && it.valueParameters.size == 1
    }
    // A separately installed compiler may target an older runtime. Only emit
    // a holder property when both the reader and the factory API are present.
    val factories = deferred?.let { relationFactories(relations) }
    val factory: FirNamedFunction
    val args: List<FirExpression>
    if (deferred != null && factories != null) {
        factory = deferred
        args = listOf(descriptors.relationFactories(factories) ?: return null)
    } else {
        args = relationArguments(relations) ?: return null
        val name = if (args.isEmpty()) NewColumnsName else NewColumnsWithRelationsName
        factory = methods.singleOrNull { it.name == name && it.valueParameters.size == args.size } ?: return null
    }
    // Resolve the runtime API before building any property references inside the singleton.
    val initializer = templateInitializer(fields, descriptors, names) ?: return null
    val receiver = descriptors.columnTemplate(initializer) ?: return null
    return factory.symbol.call(factory.symbol.resolvedReturnType, args, receiver)
}

/**
 * Emit `GeneratedRelationTypes(generatedRelationType<List<Child?>?>(), ...)`
 * once in the holder. Only concrete, non-local classifiers reach this point.
 * A factory has no row receiver and produces a fresh type on each field read.
 */
private fun ResolvedEntity.relationFactories(relations: List<EntityFieldMetadata>): FirExpression? {
    val factory = session.topLevelFunctions(GeneratedRelationTypeId).singleOrNull {
        it.fir.valueParameters.isEmpty() && it.fir.typeParameters.size == 1
    } ?: return null
    val factories = relations.map { relation ->
        factory.call(factory.resolvedReturnType, emptyList(), typeArgument = relation.valueType)
    }
    val arguments = metadataVararg(factory.resolvedReturnType, factories)
    return construct(session, GeneratedRelationTypesId, mapOf("factories" to arguments))
}

/** Runtimes without lazy factories expect a row-owned vararg in declaration order. */
@OptIn(UnresolvedExpressionTypeAccess::class)
private fun ResolvedEntity.relationArguments(relations: List<EntityFieldMetadata>): List<FirExpression>? {
    val types = relations.map { typeOfExpression(session, it.valueType) ?: return null }
    if (types.isEmpty()) return emptyList()
    val elementType = types.first().coneTypeOrNull ?: return null
    return listOf(metadataVararg(elementType, types))
}

/**
 * A fixed table name does not necessarily fix implicit column names. Explicit
 * column names, even those equal to the property spelling, bypass global naming.
 * The concrete entity determines the convention for inherited declarations.
 */
@OptIn(ClassIdBasedLocality::class)
private fun ResolvedEntity.templateNames(fields: List<EntityFieldMetadata>): ColumnTemplateNames? {
    if (owner.classId.isLocal || declaration.status.isInner || fields.isEmpty()) return null
    val rule = naming ?: return null
    if (rule is EntityNaming.Custom || fields.any { !it.canShareSeed(session) }) return null
    val global = rule == EntityNaming.Inherit
    val inherited = if (global) fields.inheritedNames() else emptySet()
    return ColumnTemplateNames(global && table?.name == null, inherited)
}

/** A column inherits the runtime strategy only when both local overrides are absent. */
private fun List<EntityFieldMetadata>.inheritedNames(): Set<String> = buildSet {
    for (field in this@inheritedNames) {
        if (field.columnName == null && field.columnNaming == EntityNaming.Inherit) {
            add(field.property.name.asString())
        }
    }
}

/**
 * Only ordinary columns store a reflective type in the shared seed. Relations
 * receive fresh KTypes in the caller and Core copies every cascade array.
 */
private fun EntityFieldMetadata.canShareSeed(session: FirSession): Boolean {
    if (columnNaming is EntityNaming.Custom || property.delegate != null) return false
    if (isColumn && !valueType.hasShareableRuntimeType(session)) return false
    return valueType.isConcreteRuntimeType(session) &&
        !valueType.containsLocalEntityClassifier(session)
}

/**
 * Reuse normal Field construction so primary keys, dimensions, defaults and
 * ignore rules stay identical. Only global name inputs are left unconverted.
 */
private fun ResolvedEntity.templateInitializer(
    fields: List<EntityFieldMetadata>,
    descriptors: EntityTypeDescriptors,
    names: ColumnTemplateNames,
): FirExpression? {
    val seeds = fields.map { it.toFieldExpression(this, descriptors, names) ?: return null }
    val fieldType = FieldClassId.constructClassLikeType(emptyArray(), false)
    // This temporary list is private to construction and is never shared with the caller.
    val list = listExpression(session, fieldType, seeds, mutable = true) ?: return null
    val arguments = mapOf(
        "fields" to list,
        "inheritedColumns" to stringArray(session, names.inheritedColumns.toList()),
        "inheritedTable" to booleanLiteral(names.inheritedTable),
    )
    return construct(session, GeneratedColumnTemplateId, arguments)
}
