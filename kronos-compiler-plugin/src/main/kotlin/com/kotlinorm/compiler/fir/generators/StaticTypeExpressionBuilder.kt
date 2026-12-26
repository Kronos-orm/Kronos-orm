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

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class, DirectDeclarationsAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.utils.isConcreteRuntimeType
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.fir.utils.runtimeMetadataType
import com.kotlinorm.compiler.utils.GeneratedScalarTypeInfoId
import com.kotlinorm.compiler.utils.ScalarDescriptorShape
import com.kotlinorm.compiler.utils.scalarDescriptorShape
import com.kotlinorm.compiler.utils.StaticContainerKindClassId
import com.kotlinorm.compiler.utils.StaticTypeArgumentClassId
import com.kotlinorm.compiler.utils.StaticTypeInfoClassId
import com.kotlinorm.compiler.utils.StaticTypeRefClassId
import com.kotlinorm.compiler.utils.StaticTypeVarianceClassId
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.substitution.substitutorByMap
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassifierSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeErrorType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionIn
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.ConeTypeParameterLookupTag
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType
import org.jetbrains.kotlin.fir.types.ConeTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.fir.types.withArguments
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.Variance

private const val SCALAR_FACTORY_ARITY = 3

/**
 * Typed query terminals need a concrete runtime target. In generic code even List<T> may
 * describe different result types on successive invocations, so leave its descriptor absent.
 */
internal fun staticTypeInfo(session: FirSession, type: ConeKotlinType): FirExpression? {
    if (!type.isConcreteRuntimeType(session)) return null
    return entityStaticTypeInfo(session, type)
}

/**
 * Fields retain their declaration identities. For Box<T : Comparable<T>>, a field of type T
 * records the parameter key and its direct Comparable<T> bound. Emit only references for
 * bounds so self-referential constraints do not recurse into another full descriptor.
 */
internal fun entityStaticTypeInfo(session: FirSession, type: ConeKotlinType): FirExpression? {
    val declared = type.runtimeMetadataType(session)
    val classifier = declared.toSymbol(session) ?: return null
    val parents = declared.metadataParents(session, classifier) ?: return null
    val shape = (if (declared is ConeClassLikeType) {
        declared.containerShape(session)
    } else {
        parameterShape(session, parents)
    }) ?: return null
    val regularClass = classifier as? FirRegularClassSymbol
    return scalarTypeInfo(session, declared, regularClass, parents, shape)
        ?: buildTypeInfo(session, declared, regularClass, parents, shape)
}

/** A field's immediate parents come from either its instantiated class or its declared parameter bounds. */
private fun ConeKotlinType.metadataParents(
    session: FirSession,
    classifier: FirClassifierSymbol<*>,
): List<ConeKotlinType>? = when {
    this is ConeErrorType -> null
    this is ConeClassLikeType && classifier is FirRegularClassSymbol -> directParents(session, classifier)
    this is ConeTypeParameterType && classifier is FirTypeParameterSymbol -> classifier.expandedBounds(session)
    else -> null
}

/** Resolve the complete bound list before following a container or emitting its static references. */
private fun FirTypeParameterSymbol.expandedBounds(session: FirSession): List<ConeKotlinType>? {
    return fir.bounds.map { bound ->
        (bound as? FirResolvedTypeRef)?.coneType?.runtimeMetadataType(session) ?: return null
    }
}

/** Keep the entire parent list or defer the descriptor if any reference is unresolved. */
private fun directParentReferences(session: FirSession, parents: List<ConeKotlinType>): FirExpression? {
    val references = parents.map { staticTypeRef(session, it) ?: return null }
    return metadataList(session, StaticTypeRefClassId, references)
}

/**
 * Materialize one Core descriptor from the resolved parent list and container shape.
 * Preserve the absence of an element type for a star projection. Enum keys belong
 * to concrete enum declarations only, never to a parameter bounded by an enum.
 */
private fun buildTypeInfo(
    session: FirSession,
    declared: ConeKotlinType,
    classifier: FirRegularClassSymbol?,
    parents: List<ConeKotlinType>,
    shape: ContainerShape,
): FirExpression? {
    // Only references are nested, so recursive bounds cannot cause infinite descriptor expansion.
    val references = directParentReferences(session, parents) ?: return null
    val arguments = linkedMapOf<String, FirExpression>(
        "type" to (staticTypeRef(session, declared) ?: return null),
        "directSupertypes" to references,
        "containerKind" to (enumEntry(session, StaticContainerKindClassId, shape.kind) ?: return null),
        "isKPojo" to booleanLiteral(declared.isKPojoLikeType(session)),
        "declarationVariances" to (classifier.declarationVariances(session) ?: return null),
    )
    shape.element?.let { arguments["elementType"] = staticTypeRef(session, it) ?: return null }
    if (classifier?.classKind == ClassKind.ENUM_CLASS) {
        arguments["enumKey"] = stringLiteral(classifier.classId.asFqNameString())
    }
    return construct(session, StaticTypeInfoClassId, arguments)
}

/**
 * Replace a fixed descriptor, such as the Long result of count(), with a read of Core's
 * immutable graph. Older libraries without this helper still receive the full constructor
 * expression. The same check applies to fields, direct tasks and typed query terminals.
 */
private fun scalarTypeInfo(
    session: FirSession,
    declared: ConeKotlinType,
    classifier: FirRegularClassSymbol?,
    parents: List<ConeKotlinType>,
    container: ContainerShape
): FirExpression? {
    if (container.kind != "NONE" || classifier == null || declared !is ConeClassLikeType) return null
    if (!declared.isScalarCandidate(classifier)) return null
    val key = declared.classifierKey(session) ?: return null
    val shape = scalarDescriptorShape(key, parents, ConeKotlinType::matchesScalarParent) ?: return null
    return session.scalarFactoryCall(key, declared, shape)
}

private fun ConeClassLikeType.isScalarCandidate(classifier: FirRegularClassSymbol): Boolean =
    classifier.classKind == ClassKind.CLASS && classifier.typeParameterSymbols.isEmpty() &&
        typeArguments.isEmpty() && lookupTag.classId == classifier.classId

/** Only a matching runtime entry can replace the original descriptor constructor. */
private fun FirSession.scalarFactoryCall(
    key: String, declared: ConeClassLikeType, shape: ScalarDescriptorShape
): FirExpression? {
    val factory = topLevelFunctions(GeneratedScalarTypeInfoId).singleOrNull() ?: return null
    if (!factory.matchesScalarFactory()) return null
    return factory.call(factory.resolvedReturnType, listOf(
        stringLiteral(key), booleanLiteral(declared.isMarkedNullable),
        booleanLiteral(shape == ScalarDescriptorShape.SERIALIZABLE)
    ))
}

/** Check the declaration before resolving parameter types from a potentially older Core. */
private fun FirNamedFunctionSymbol.matchesScalarFactory(): Boolean {
    val parameters = fir.valueParameters
    if (fir.status.isSuspend || fir.receiverParameter != null ||
        fir.contextParameters.isNotEmpty() || typeParameterSymbols.isNotEmpty()
    ) return false
    return parameters.size == SCALAR_FACTORY_ARITY && !resolvedReturnType.isMarkedNullable &&
        resolvedReturnType.classId == StaticTypeInfoClassId && hasScalarParameters()
}

private fun FirNamedFunctionSymbol.hasScalarParameters(): Boolean {
    val parameters = fir.valueParameters
    return parameters[0].symbol.resolvedReturnType.classId == StandardClassIds.String &&
        parameters[1].symbol.resolvedReturnType.classId == StandardClassIds.Boolean &&
        parameters[2].symbol.resolvedReturnType.classId == StandardClassIds.Boolean
}

/** A bare ConeClassLikeType argument is invariant. Reject stars, projections and flexible types. */
private fun ConeKotlinType.matchesScalarParent(key: String, argument: String?): Boolean {
    if (this !is ConeClassLikeType || this is ConeErrorType || isMarkedNullable ||
        lookupTag.classId.asFqNameString() != key
    ) return false
    if (argument == null) return typeArguments.isEmpty()
    val child = typeArguments.singleOrNull() as? ConeClassLikeType ?: return false
    return child.matchesScalarArgument(argument)
}

private fun ConeClassLikeType.matchesScalarArgument(argument: String): Boolean =
    this !is ConeErrorType && !isMarkedNullable && typeArguments.isEmpty() && lookupTag.classId.asFqNameString() == argument

/** Descriptor lists have a fixed Core element type. Only columns and indexes require mutable storage. */
private fun metadataList(session: FirSession, elementId: ClassId, values: List<FirExpression>): FirExpression? =
    listExpression(session, elementId.constructClassLikeType(emptyArray(), false), values, mutable = false)

/**
 * Keep declaration-site variance distinct from projections at the use site.
 * A type parameter has no parameters of its own and therefore emits an empty list.
 */
private fun FirRegularClassSymbol?.declarationVariances(session: FirSession): FirExpression? {
    val entries = this?.fir?.typeParameters.orEmpty().map { parameter ->
        val name = parameter.symbol.fir.variance.metadataName()
        enumEntry(session, StaticTypeVarianceClassId, name) ?: return null
    }
    return metadataList(session, StaticTypeVarianceClassId, entries)
}

/** Translate FIR declaration variance into the corresponding Core metadata enum name. */
private fun Variance.metadataName(): String = when (this) {
    Variance.INVARIANT -> "INVARIANT"
    Variance.IN_VARIANCE -> "IN"
    Variance.OUT_VARIANCE -> "OUT"
}

/** A named class nested inside a local declaration also lacks a stable metadata key. */
@OptIn(ClassIdBasedLocality::class)
private fun ConeKotlinType.classifierKey(session: FirSession): String? = when (this) {
    is ConeErrorType -> null
    is ConeClassLikeType -> lookupTag.classId.takeUnless { it.isLocal }?.asFqNameString()
    is ConeTypeParameterType -> (toSymbol(session) as? FirTypeParameterSymbol)?.staticKey()
    else -> null
}

/**
 * Encode the stable classifier key and every projected argument. Reject the whole
 * descriptor when a nested reference cannot be represented by Core.
 */
private fun staticTypeRef(session: FirSession, type: ConeKotlinType): FirExpression? {
    val key = type.classifierKey(session) ?: return null
    val parameters = linkedMapOf<String, FirExpression>(
        "key" to stringLiteral(key),
        "nullable" to booleanLiteral(type.isMarkedNullable),
    )
    // Leaves dominate both scalar fields and their parent references. Core already
    // supplies an immutable empty list, so emit no list construction at these sites.
    if (type.typeArguments.isNotEmpty()) {
        val arguments = type.typeArguments.map { staticTypeArgument(session, it) ?: return null }
        parameters["arguments"] = metadataList(session, StaticTypeArgumentClassId, arguments) ?: return null
    }
    return construct(session, StaticTypeRefClassId, parameters)
}

/**
 * Preserve each use-site projection, including a star without a child reference.
 * A failed nested type lookup invalidates the descriptor instead of dropping
 * the argument, which would change the meaning of every following position.
 */
private fun staticTypeArgument(session: FirSession, projection: ConeTypeProjection): FirExpression? {
    val variance = enumEntry(session, StaticTypeVarianceClassId, projection.kind.name) ?: return null
    val arguments = linkedMapOf<String, FirExpression>("variance" to variance)
    // Only a star may omit the actual type from the Core constructor.
    if (projection != ConeStarProjection) {
        val value = (projection as? ConeKotlinTypeProjection)?.type?.runtimeMetadataType(session) ?: return null
        arguments["type"] = staticTypeRef(session, value) ?: return null
    }
    return construct(session, StaticTypeArgumentClassId, arguments)
}

/**
 * Match the registry key emitted by StaticTypeResolver. The qualified owner separates two
 * unrelated T declarations, while the index identifies the slot in declaration order.
 */
@OptIn(ClassIdBasedLocality::class)
private fun FirTypeParameterSymbol.staticKey(): String? {
    val owner = containingDeclarationSymbol
    val (ownerKey, parameters) = when (owner) {
        is FirRegularClassSymbol -> {
            if (owner.classId.isLocal) return null
            owner.classId.asFqNameString() to owner.typeParameterSymbols
        }
        is FirNamedFunctionSymbol -> {
            if (owner.callableId.isLocal) return null
            owner.callableId.asSingleFqName().asString() to owner.typeParameterSymbols
        }
        else -> return null
    }
    // Match by symbol rather than name when nested scopes shadow a type parameter.
    val index = parameters.indexOf(this)
    if (index < 0) return null
    return "type-parameter:$ownerKey:${name.asString()}:$index"
}

private data class ContainerShape(val kind: String, val element: ConeKotlinType? = null)

/**
 * A type parameter can be bounded by an iterable or a map, including via another parameter.
 * Inspect bounds by symbol and stop at concrete classes, preserving map precedence across bounds.
 */
private fun parameterShape(
    session: FirSession,
    bounds: List<ConeKotlinType>,
    seen: MutableSet<ConeTypeParameterLookupTag> = mutableSetOf(),
): ContainerShape? {
    var result = ContainerShape("NONE")
    for (bound in bounds) {
        // Repeated parameter bounds contribute no new container information.
        if (bound is ConeTypeParameterType && !seen.add(bound.lookupTag)) continue
        val shape = bound.boundShape(session, seen) ?: return null
        if (shape.kind == "MAP") return shape
        if (shape.kind == "ITERABLE") result = shape
    }
    return result
}

/** Follow a parameter bound recursively, stopping once its concrete container is known. */
private fun ConeKotlinType.boundShape(
    session: FirSession,
    seen: MutableSet<ConeTypeParameterLookupTag>,
): ContainerShape? {
    if (this is ConeClassLikeType) return containerShape(session)
    if (this !is ConeTypeParameterType) return null
    val symbol = toSymbol(session) as? FirTypeParameterSymbol ?: return null
    val bounds = symbol.expandedBounds(session) ?: return null
    return parameterShape(session, bounds, seen)
}

/**
 * Prefer maps over iterable supertypes when a custom class implements both contracts.
 * Primitive arrays have no type argument, so obtain their element from the compiler.
 */
private fun ConeClassLikeType.containerShape(session: FirSession): ContainerShape? {
    val id = lookupTag.classId
    val primitive = StandardClassIds.elementTypeByPrimitiveArrayType[id]
        ?: StandardClassIds.elementTypeByUnsignedArrayType[id]
    if (primitive != null) return ContainerShape("PRIMITIVE_ARRAY", primitive.constructClassLikeType(emptyArray(), false))
    if (id == StandardClassIds.Array) return ContainerShape("ARRAY", elementType(session))

    // Nullability belongs to the field, not to the classifier being matched.
    val map = StandardClassIds.Map.constructClassLikeType(arrayOf(ConeStarProjection, ConeStarProjection), true)
    if (isSubtypeOf(map, session)) return ContainerShape("MAP")
    val iterable = StandardClassIds.Iterable.constructClassLikeType(arrayOf(ConeStarProjection), true)
    if (!isSubtypeOf(iterable, session)) return ContainerShape("NONE")
    val parent = findIterable(session, mutableSetOf()) ?: return null
    return ContainerShape("ITERABLE", parent.elementType(session))
}

/** Read both projected and invariant elements. A star has no explicit value type. */
private fun ConeClassLikeType.elementType(session: FirSession): ConeKotlinType? =
    (typeArguments.singleOrNull() as? ConeKotlinTypeProjection)?.type?.runtimeMetadataType(session)

/**
 * Follow instantiated parents so a class such as Rows<K,V> : Iterable<V> exposes V.
 * A diamond may reach the same classifier twice, but Kotlin permits only one Iterable element.
 */
private fun ConeClassLikeType.findIterable(session: FirSession, visited: MutableSet<ClassId>): ConeClassLikeType? {
    val id = lookupTag.classId
    if (id == StandardClassIds.Iterable) return this
    if (!visited.add(id)) return null
    val classifier = session.symbolProvider.getClassLikeSymbolByClassId(id) as? FirRegularClassSymbol ?: return null
    return directParents(session, classifier)?.firstNotNullOfOrNull { it.findIterable(session, visited) }
}

/**
 * Substitute the owner's arguments at each inheritance edge. If a parent is still unresolved
 * return null for the complete list so a missing edge cannot become a false negative in a codec.
 */
private fun ConeClassLikeType.directParents(
    session: FirSession,
    classifier: FirRegularClassSymbol,
): List<ConeClassLikeType>? {
    val stars = mutableSetOf<ConeTypeParameterLookupTag>()
    val substitution = classifier.typeParameterSymbols.zip(typeArguments).mapNotNull { (parameter, argument) ->
        if (argument == ConeStarProjection) stars += parameter.toLookupTag()
        (argument as? ConeKotlinTypeProjection)?.type?.let { parameter to it }
    }.toMap()
    val substitutor = substitutorByMap(substitution, session)
    // A typealias may expose a different classifier and arguments after substitution.
    return classifier.fir.superTypeRefs.map { ref ->
        val parent = (ref as? FirResolvedTypeRef)?.coneType?.runtimeMetadataType(session)
            as? ConeClassLikeType ?: return null
        // A star is a projection, so the ordinary type substitutor cannot represent it.
        val projected = if (stars.isEmpty()) parent else parent.projectStars(stars)
        substitutor.substituteOrSelf(projected).runtimeMetadataType(session) as? ConeClassLikeType ?: return null
    }
}

/**
 * Carry stars through an inheritance edge before substituting concrete types.
 * For Box<T> implementing Iterable<List<T>>, Box<*> exposes Iterable<List<*>>.
 * Match by parameter identity so a nested declaration's own T stays untouched.
 */
private fun ConeClassLikeType.projectStars(stars: Set<ConeTypeParameterLookupTag>): ConeClassLikeType =
    withArguments { argument ->
        val nested = (argument as? ConeKotlinTypeProjection)?.type
        when {
            nested is ConeTypeParameterType && nested.lookupTag in stars -> ConeStarProjection
            nested !is ConeClassLikeType || nested.typeArguments.isEmpty() -> argument
            // Rebuild nested arguments without losing their use-site variance.
            argument is ConeKotlinTypeProjectionIn -> ConeKotlinTypeProjectionIn(nested.projectStars(stars))
            argument is ConeKotlinTypeProjectionOut -> ConeKotlinTypeProjectionOut(nested.projectStars(stars))
            else -> nested.projectStars(stars)
        }
    }
