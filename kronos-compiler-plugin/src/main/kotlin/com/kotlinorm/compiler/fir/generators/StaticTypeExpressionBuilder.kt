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
import com.kotlinorm.compiler.utils.StaticContainerKindClassId
import com.kotlinorm.compiler.utils.StaticTypeArgumentClassId
import com.kotlinorm.compiler.utils.StaticTypeInfoClassId
import com.kotlinorm.compiler.utils.StaticTypeRefClassId
import com.kotlinorm.compiler.utils.StaticTypeVarianceClassId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.substitution.substitutorByMap
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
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
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.fir.types.withArguments
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.StandardClassIds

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
    val declared = type.fullyExpandedType(session)
    val classifier = declared.toSymbol(session)
    val parents = when {
        declared is ConeErrorType -> return null
        declared is ConeClassLikeType && classifier is FirRegularClassSymbol ->
            declared.directParents(session, classifier) ?: return null
        declared is ConeTypeParameterType && classifier is FirTypeParameterSymbol ->
            classifier.fir.bounds.map { bound ->
                (bound as? FirResolvedTypeRef)?.coneType?.fullyExpandedType(session) ?: return null
            }
        else -> return null
    }
    // Bind each immediate parent independently. A missing reference invalidates the descriptor.
    val references = parents.map { staticTypeRef(session, it) ?: return null }
    val refSymbol = session.symbolProvider.getClassLikeSymbolByClassId(StaticTypeRefClassId) as? FirRegularClassSymbol
        ?: return null
    val refList = listExpression(session, refSymbol.constructType(emptyArray(), false), references) ?: return null
    val shape = when (declared) {
        is ConeClassLikeType -> declared.containerShape(session) ?: return null
        else -> parameterShape(session, parents) ?: return null
    }
    val container = enumEntry(session, StaticContainerKindClassId, shape.kind) ?: return null
    val infoArguments = linkedMapOf<String, FirExpression>(
        "type" to (staticTypeRef(session, declared) ?: return null),
        "directSupertypes" to refList,
        "containerKind" to container,
        "isKPojo" to booleanLiteral(declared.isKPojoLikeType(session)),
    )
    // A star projection has no concrete element. Preserve the star in the root descriptor.
    shape.element?.let { infoArguments["elementType"] = staticTypeRef(session, it) ?: return null }
    val varianceClass = session.symbolProvider.getClassLikeSymbolByClassId(StaticTypeVarianceClassId)
        as? FirRegularClassSymbol ?: return null
    val variances = (classifier as? FirRegularClassSymbol)?.fir?.typeParameters.orEmpty().map { parameter ->
        val name = when (parameter.symbol.fir.variance) {
            org.jetbrains.kotlin.types.Variance.INVARIANT -> "INVARIANT"
            org.jetbrains.kotlin.types.Variance.IN_VARIANCE -> "IN"
            org.jetbrains.kotlin.types.Variance.OUT_VARIANCE -> "OUT"
        }
        enumEntry(session, StaticTypeVarianceClassId, name) ?: return null
    }
    infoArguments["declarationVariances"] = listExpression(
        session,
        varianceClass.constructType(emptyArray(), false),
        variances,
    ) ?: return null
    if (classifier is FirRegularClassSymbol && classifier.classKind == org.jetbrains.kotlin.descriptors.ClassKind.ENUM_CLASS) {
        infoArguments["enumKey"] = stringLiteral(classifier.classId.asFqNameString())
    }
    return construct(session, StaticTypeInfoClassId, infoArguments)
}

/**
 * Encode a stable classifier key and each projected argument. Check locality of the whole
 * ClassId, since even a named nested class is unstable if its enclosing class is local.
 */
@OptIn(ClassIdBasedLocality::class)
private fun staticTypeRef(session: FirSession, type: ConeKotlinType): FirExpression? {
    // Neither errors nor local classes have reusable metadata keys.
    val key = when (type) {
        is ConeErrorType -> return null
        is ConeClassLikeType -> type.lookupTag.classId.takeUnless { it.isLocal }?.asFqNameString()
        is ConeTypeParameterType -> (type.toSymbol(session) as? FirTypeParameterSymbol)?.staticKey()
        else -> null
    } ?: return null
    val argumentSymbol = session.symbolProvider.getClassLikeSymbolByClassId(StaticTypeArgumentClassId)
        as? FirRegularClassSymbol ?: return null
    val arguments = type.typeArguments.map { projection ->
        // Core uses the Kotlin projection names, including STAR for an absent child.
        val variance = projection.kind.name
        val value = (projection as? ConeKotlinTypeProjection)
            ?.type?.fullyExpandedType(session)
        if (variance != "STAR" && value == null) return null
        val named = linkedMapOf<String, FirExpression>(
            "variance" to (enumEntry(session, StaticTypeVarianceClassId, variance) ?: return null),
        )
        if (value != null) named["type"] = staticTypeRef(session, value) ?: return null
        construct(session, StaticTypeArgumentClassId, named) ?: return null
    }
    val args = listExpression(session, argumentSymbol.constructType(emptyArray(), false), arguments) ?: return null
    return construct(
        session,
        StaticTypeRefClassId,
        mapOf(
            "key" to stringLiteral(key),
            "nullable" to booleanLiteral(type.isMarkedNullable),
            "arguments" to args,
        ),
    )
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
        val shape = when (bound) {
            is ConeClassLikeType -> bound.containerShape(session) ?: return null
            is ConeTypeParameterType -> {
                // Never expand a cyclic bound twice.
                if (!seen.add(bound.lookupTag)) continue
                val symbol = bound.toSymbol(session) as? FirTypeParameterSymbol ?: return null
                val parents = symbol.fir.bounds.map {
                    (it as? FirResolvedTypeRef)?.coneType?.fullyExpandedType(session) ?: return null
                }
                parameterShape(session, parents, seen) ?: return null
            }
            else -> return null
        }
        if (shape.kind == "MAP") return shape
        if (shape.kind == "ITERABLE") result = shape
    }
    return result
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
    (typeArguments.singleOrNull() as? ConeKotlinTypeProjection)?.type?.fullyExpandedType(session)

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
        val parent = (ref as? FirResolvedTypeRef)?.coneType?.fullyExpandedType(session)
            as? ConeClassLikeType ?: return null
        // A star is a projection, so the ordinary type substitutor cannot represent it.
        val projected = if (stars.isEmpty()) parent else parent.projectStars(stars)
        substitutor.substituteOrSelf(projected).fullyExpandedType(session) as? ConeClassLikeType ?: return null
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
