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

import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.model.EntityPropertyMapping
import com.kotlinorm.compiler.model.MappingAction
import com.kotlinorm.compiler.utils.CascadeAnnotationClassId
import com.kotlinorm.compiler.utils.IgnoreAnnotationClassId
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.SerializeAnnotationClassId
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.canSeeInternalsOf
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataKey
import org.jetbrains.kotlin.fir.declarations.FirDeclarationDataRegistry
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.extractEnumValueArgumentInfo
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.toAnnotationClassIdSafe
import org.jetbrains.kotlin.fir.declarations.utils.hasExplicitBackingField
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.isSubclassOf
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.resolve.substitution.substitutorByMap
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeErrorType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

private object MappingKey : FirDeclarationDataKey()
internal var FirProperty.entityMapping: EntityPropertyMapping? by FirDeclarationDataRegistry.data(MappingKey)
    private set

/** Carry resolved annotations into IR so binary and source properties use one mapping contract. */
internal fun FirProperty.captureEntityMapping(session: FirSession) {
    // Never publish a partially decoded @Ignore as a complete mapping for IR.
    entityMapping = resolvedEntityMapping(session)
}

/** Projection resolution can run before property checkers publish their mapping. */
private fun FirProperty.readMapping(session: FirSession) = EntityPropertyMapping(
    ignored = ignoredActions(session),
    serialized = hasAnnotation(SerializeAnnotationClassId, session),
    cascade = hasAnnotation(CascadeAnnotationClassId, session),
)

/** Field references can read row metadata only when that property is present in the generated field list. */
internal fun FirProperty.isStoredInEntityMetadata(session: FirSession): Boolean =
    name !in entityMetadataNames && !(entityMapping ?: readMapping(session)).ignores(MappingAction.ALL)

/** Exclude compiler metadata and unresolved declarations before exposing source fields in a projection. */
internal fun FirProperty.isKronosColumn(session: FirSession): Boolean {
    if (name in entityMetadataNames) return false
    val type = resolvedPublicType() ?: return false
    return (entityMapping ?: readMapping(session)).isColumn(type.representsKPojoRelation(session))
}

/**
 * For typealias Users = List<User?>, fullyExpandedType exposes List and its element.
 * Core loads one element level. A Map key or the inner User in List<List<User>> is not a target.
 */
internal fun ConeKotlinType.representsKPojoRelation(session: FirSession): Boolean {
    val type = fullyExpandedType(session)
    if (type.isKPojoLikeType(session)) return true
    val element = (type.typeArguments.singleOrNull() as? ConeKotlinTypeProjection)?.type ?: return false
    val iterable = KotlinStdlib.iterable.constructClassLikeType(arrayOf(ConeStarProjection), true)
    val array = KotlinStdlib.array.constructClassLikeType(arrayOf(ConeStarProjection), true)
    return (type.isSubtypeOf(iterable, session) || type.isSubtypeOf(array, session)) &&
        element.isKPojoLikeType(session)
}

/** A bare @Ignore applies to all operations. Unknown future targets remain preserved as names. */
private fun FirProperty.ignoredActions(session: FirSession): Set<String> {
    val ignore = getAnnotationByClassId(IgnoreAnnotationClassId, session) ?: return emptySet()
    val targets = ignore.findArgumentByName(MappingAnnotations.ignoreTargets)
        ?: return setOf(MappingAction.ALL.name)
    return buildSet { collectIgnoredActions(targets) }
}

/**
 * Resolve the mapping at declaration generation without asking FIR to advance
 * the property's phase. Null means an annotation type or explicit ignore
 * target is not resolved yet. Default @Ignore targets ALL, while @Ignore([])
 * is an explicit empty set and leaves the property mapped.
 */
internal fun FirProperty.resolvedEntityMapping(session: FirSession): EntityPropertyMapping? {
    // A completed property checker already validated every annotation argument.
    // Earlier lookups and binary properties still need the full resolution below.
    entityMapping?.let { return it }
    val ignored = linkedSetOf<String>()
    var serialized = false
    var cascade = false
    for (annotation in annotations) {
        when (annotation.toAnnotationClassIdSafe(session) ?: return null) {
            SerializeAnnotationClassId -> serialized = true
            CascadeAnnotationClassId -> cascade = true
            IgnoreAnnotationClassId -> {
                val argument = annotation.findArgumentByName(MappingAnnotations.ignoreTargets, true)
                if (argument != null) {
                    if (!ignored.collectIgnoredActions(argument)) return null
                } else {
                    // Binary annotations only carry the resolved mapping, without a source call.
                    if (!annotation.hasResolvedArgumentMapping() || annotation.argumentMapping.mapping.isNotEmpty()) return null
                    ignored.add(MappingAction.ALL.name)
                }
            }
        }
    }
    return EntityPropertyMapping(ignored, serialized, cascade)
}

/**
 * Keep known targets for early projection lookups, but report incomplete arrays
 * to declaration generation so unresolved targets cannot alter read/write rules.
 */
private fun MutableSet<String>.collectIgnoredActions(value: FirExpression): Boolean {
    val values = value.annotationArrayElements() ?: return false
    var complete = true
    for (element in values) {
        val action = element.extractEnumValueArgumentInfo()?.enumEntryName
        if (action == null) complete = false else add(action.asString())
    }
    return complete
}

/**
 * Enumerate user properties in declaration order. A computed or delegated
 * property can contribute column metadata even though dynamic writes have
 * no corresponding raw storage. Directional ignore rules are applied later.
 */
@OptIn(DirectDeclarationsAccess::class)
internal fun FirClass.declaredEntityProperties(): List<FirProperty> =
    declarations.filterIsInstance<FirProperty>().filter {
        it.name !in entityMetadataNames && it.receiverParameter == null &&
            it.status.modality != Modality.ABSTRACT && !it.status.isExpect
    }

/**
 * Keep annotations on the declaring property. The getter type determines
 * relation semantics, while the value stored in the field determines the
 * database type, type token and codec used for hydration.
 */
internal data class EntityProperty(
    val declaration: FirProperty,
    val publicType: ConeKotlinType,
    val storageType: ConeKotlinType,
    val owner: FirClassSymbol<*>,
)

/**
 * A getter can already have its resolved signature while the inferred property
 * type is still being published. Never derive that signature from the initializer:
 * inference may approximate a local, anonymous or more specific implementation type.
 */
private fun FirProperty.resolvedPublicType(): ConeKotlinType? =
    (returnTypeRef as? FirResolvedTypeRef)?.coneType ?: (getter?.returnTypeRef as? FirResolvedTypeRef)?.coneType

/**
 * A method-local type has a usable KType but no stable key for the module-wide
 * static type registry. This also applies to List<LocalRow> and nested aliases.
 * Check only after descriptor generation failed, avoiding an extra traversal
 * for normal fields and preserving failures unrelated to local classifiers.
 */
@OptIn(ClassIdBasedLocality::class)
internal fun ConeKotlinType.containsLocalEntityClassifier(session: FirSession): Boolean {
    val type = fullyExpandedType(session) as? ConeClassLikeType ?: return false
    if (type is ConeErrorType) return false
    return type.lookupTag.classId.isLocal || type.typeArguments.any { argument ->
        (argument as? ConeKotlinTypeProjection)?.type?.containsLocalEntityClassifier(session) == true
    }
}

/**
 * An explicit backing field can narrow the getter's type, e.g. a Number
 * exposing a stored Long. Never use the wider type while that field is
 * unresolved. Computed properties have only their declared value type.
 */
@OptIn(SymbolInternals::class)
internal fun FirProperty.resolvedEntityStorageType(): ConeKotlinType? {
    if (!hasExplicitBackingField) return resolvedPublicType()
    return (symbol.backingFieldSymbol?.fir?.returnTypeRef as? FirResolvedTypeRef)?.coneType
}

/**
 * Resolve both sides of a property in the consuming entity. For a Number
 * backed by T on Base<T>, a derived Base<Long> must still expose Number
 * but generate Long metadata. Ordinary properties need only one substitution.
 */
internal fun FirProperty.asEntityProperty(
    owner: FirClassSymbol<*>,
    substitute: (ConeKotlinType) -> ConeKotlinType = { it },
): EntityProperty? {
    val publicType = resolvedPublicType() ?: return null
    val storageType = resolvedEntityStorageType() ?: return null
    val exposed = substitute(publicType)
    val stored = if (storageType === publicType) exposed else substitute(storageType)
    return EntityProperty(this, exposed, stored, owner)
}

/**
 * For Left : Base and Right : Base, an override declared by Right takes precedence
 * over a declaration inherited unchanged through Left, regardless of parent order.
 * A shared declaration must agree on its substituted type along both paths.
 * Do not invent a winner for unrelated declarations or incompatible substitutions.
 */
private fun EntityProperty.mergeInherited(other: EntityProperty, session: FirSession): EntityProperty? {
    if (declaration === other.declaration) {
        return takeIf { publicType == other.publicType && storageType == other.storageType }
    }
    // Compare declaration owners, since the direct parents may be siblings.
    fun FirClassSymbol<*>.specializes(base: FirClassSymbol<*>) =
        isSubclassOf(base.toLookupTag(), session, isStrict = true, lookupInterfaces = true)
    return when {
        owner.specializes(other.owner) -> this
        other.owner.specializes(owner) -> other
        else -> null
    }
}

/**
 * Collect the model's declarations first, then the inherited properties of
 * each parent in supertype order. A local override owns its name even when
 * ignored. Never query the model's generated scope during member generation.
 */
internal fun FirClass.completeEntityProperties(session: FirSession): List<EntityProperty>? =
    collectEntityProperties(session, emptySet(), emptySet()) { it }

/**
 * Resolve all property types in the current class and pass its type arguments
 * into every inheritance edge. For Middle<Long> extending Base<List<U?>>,
 * the recursive call sees Base<List<Long?>> before it visits Base's fields.
 *
 * Preserve separate paths through a diamond until competing declarations
 * have been checked. Only an unambiguous override can replace the first
 * occurrence, and it keeps that occurrence's position in the column list.
 */
private fun FirClass.collectEntityProperties(
    session: FirSession,
    hidden: Set<Name>,
    path: Set<FirClassSymbol<*>>,
    substitute: (ConeKotlinType) -> ConeKotlinType,
): List<EntityProperty>? {
    val fields = localEntityFields(session, hidden, path.isNotEmpty(), substitute) ?: return null
    // Freeze local overrides before merging siblings. A property discovered on
    // the first inheritance path does not hide an override on the second path.
    val overridden = hidden + fields.keys
    val ancestors = path + symbol
    for (reference in superTypeRefs) {
        val declared = (reference as? FirResolvedTypeRef)?.coneType ?: return null
        val type = substitute(declared).fullyExpandedType(session) as? ConeClassLikeType ?: return null
        val inherited = type.inheritedFields(session, overridden, ancestors) ?: return null
        if (!fields.mergeInheritedFields(inherited, session)) return null
    }
    return fields.values.toList()
}

/**
 * Select declared properties in source order. Only inherited fields have a
 * visibility boundary, so a private field of the entity itself is still mapped.
 * An unknown visibility leaves the entire list unresolved.
 */
private fun FirClass.localEntityFields(
    session: FirSession,
    hidden: Set<Name>,
    inherited: Boolean,
    substitute: (ConeKotlinType) -> ConeKotlinType,
): MutableMap<Name, EntityProperty>? {
    val fields = linkedMapOf<Name, EntityProperty>()
    for (property in declaredEntityProperties()) {
        if (property.name in hidden) continue
        // A source override owns the name before annotations are interpreted.
        if (inherited && !(property.inheritableFrom(session) ?: return null)) continue
        fields[property.name] = property.asEntityProperty(symbol, substitute) ?: return null
    }
    return fields
}

/** Internal declarations can cross a Kotlin module boundary only through an allowed dependency or friend. */
private fun FirProperty.inheritableFrom(session: FirSession): Boolean? {
    val visibility = status.visibility
    if (Visibilities.isPrivate(visibility)) return false
    return when (visibility) {
        Visibilities.Internal -> session.moduleData.canSeeInternalsOf(moduleData)
        Visibilities.Public, Visibilities.Protected -> true
        else -> null
    }
}

/**
 * Bind a single inheritance edge. A local parent can share its class ID with
 * another declaration, so only a repeated symbol on this path proves a cycle.
 * Keep a missing parent distinct from the two known roots with no entity fields.
 */
@OptIn(SymbolInternals::class)
private fun ConeClassLikeType.inheritedFields(
    session: FirSession,
    hidden: Set<Name>,
    ancestors: Set<FirClassSymbol<*>>,
): List<EntityProperty>? {
    val id = lookupTag.classId
    if (id == KPojoClassId || id == StandardClassIds.Any) return emptyList()
    val parent = toSymbol(session) as? FirRegularClassSymbol ?: return null
    if (parent in ancestors) return null
    // Bind type arguments at this edge before recursing into the parent's own hierarchy.
    val substitution = parent.propertySubstitution(session, this) ?: return null
    return parent.fir.collectEntityProperties(session, hidden, ancestors, substitution)
}

/** Keep the first column position even when a more specific override wins a later diamond path. */
private fun MutableMap<Name, EntityProperty>.mergeInheritedFields(
    inherited: List<EntityProperty>,
    session: FirSession,
): Boolean {
    for (field in inherited) {
        val name = field.declaration.name
        val previous = putIfAbsent(name, field) ?: continue
        this[name] = previous.mergeInherited(field, session) ?: return false
    }
    return true
}

/** Bind class parameters by symbol. A raw or star parent cannot supply a concrete property type. */
private fun FirRegularClassSymbol.propertySubstitution(
    session: FirSession,
    type: ConeClassLikeType,
): ((ConeKotlinType) -> ConeKotlinType)? {
    if (typeParameterSymbols.size != type.typeArguments.size) return null
    val replacements = typeParameterSymbols.zip(type.typeArguments).associate { (parameter, argument) ->
        parameter to ((argument as? ConeKotlinTypeProjection)?.type ?: return null)
    }
    return substitutorByMap(replacements, session)::substituteOrSelf
}
