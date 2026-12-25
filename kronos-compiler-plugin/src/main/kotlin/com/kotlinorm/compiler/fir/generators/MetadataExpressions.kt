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

import com.kotlinorm.compiler.utils.GeneratedTypeListId
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.fir.declarations.FirEnumEntry
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVarargArgumentsExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.ConstantValueKind
import org.jetbrains.kotlin.types.Variance

/**
 * Bind each generated argument to its actual Core constructor parameter. Names may skip
 * optional parameters, for example Field(name = ..., columnName = ..., typeInfo = ...).
 * Leave omitted arguments to the constructor so their defaults stay owned by Core.
 */
internal fun construct(
    session: FirSession,
    classId: ClassId,
    namedArguments: Map<String, FirExpression>,
): FirExpression? {
    val classifier = session.symbolProvider.getClassLikeSymbolByClassId(classId) as? FirRegularClassSymbol
        ?: return null
    val constructor = classifier.fir.declarations.filterIsInstance<FirConstructor>().singleOrNull() ?: return null
    // Preserve constructor order even when arguments were collected by annotation kind.
    val bindings = constructor.valueParameters.mapNotNull { parameter ->
        namedArguments[parameter.name.asString()]?.let { it to parameter }
    }.toMap(linkedMapOf())
    if (bindings.size != namedArguments.size) return null
    return buildFunctionCall {
        coneTypeOrNull = classifier.constructType(emptyArray(), false)
        argumentList = buildResolvedArgumentList(
            buildArgumentList { arguments += bindings.keys },
            bindings,
        )
        calleeReference = buildResolvedNamedReference {
            name = SpecialNames.INIT
            resolvedSymbol = constructor.symbol
        }
    }
}

/**
 * Entity columns and indexes need independent mutable lists, even when empty.
 * Empty descriptors use the standard empty list. Non-empty descriptor lists
 * must reject indexed mutation, including calls from Java and mutable casts.
 */
internal fun listExpression(
    session: FirSession,
    elementType: ConeKotlinType,
    values: List<FirExpression>,
    mutable: Boolean,
): FirExpression? {
    val factory = when {
        mutable -> KotlinStdlib.mutableListOf
        values.isEmpty() -> KotlinStdlib.listOfFunction
        else -> GeneratedTypeListId
    }
    val listType = if (mutable) StandardClassIds.MutableList else StandardClassIds.List
    // Resolve the overload before constructing the argument array.
    val function = session.topLevelFunctions(factory).singleOrNull { candidate ->
        val parameters = candidate.fir.valueParameters
        if (values.isEmpty()) parameters.isEmpty() else parameters.singleOrNull()?.isVararg == true
    } ?: return null
    val arguments = if (values.isEmpty()) emptyList() else listOf(metadataVararg(elementType, values))
    return function.call(listType.constructClassLikeType(arrayOf(elementType), false), arguments, typeArgument = elementType)
}

/** The vararg array is covariant even when the returned mutable list is invariant. */
internal fun metadataVararg(elementType: ConeKotlinType, values: List<FirExpression>) =
    buildVarargArgumentsExpression {
        coneElementTypeOrNull = elementType
        coneTypeOrNull = KotlinStdlib.array.constructClassLikeType(
            arrayOf(ConeKotlinTypeProjectionOut(elementType)), false
        )
        arguments += values
    }

/**
 * Build a fully resolved call with the original parameter symbols. Calls to
 * generic Map members carry the substituted output type from the caller, and
 * typeOf receives the exact field type as its explicit type argument.
 */
internal fun FirNamedFunctionSymbol.call(
    returnType: ConeKotlinType,
    arguments: List<FirExpression>,
    receiver: FirExpression? = null,
    typeArgument: ConeKotlinType? = null,
) = buildFunctionCall {
    coneTypeOrNull = returnType
    dispatchReceiver = receiver
    explicitReceiver = receiver
    if (typeArgument != null) typeArguments += buildTypeProjectionWithVariance {
        variance = Variance.INVARIANT
        typeRef = buildResolvedTypeRef { coneType = typeArgument }
    }
    // Every call here supplies all parameters (a vararg array occupies one slot).
    // Bind directly to avoid a temporary list of pairs for each metadata node.
    val parameters = this@call.fir.valueParameters
    val bindings = linkedMapOf<FirExpression, FirValueParameter>()
    for (index in arguments.indices) bindings[arguments[index]] = parameters[index]
    argumentList = buildResolvedArgumentList(buildArgumentList { this.arguments.addAll(arguments) }, bindings)
    calleeReference = buildResolvedNamedReference {
        name = this@call.name
        resolvedSymbol = this@call
    }
}

/** Resolve an enum singleton by declaration identity for a generated constructor argument. */
internal fun enumEntry(session: FirSession, classId: ClassId, name: String): FirExpression? {
    val enumClass = session.symbolProvider.getClassLikeSymbolByClassId(classId) as? FirRegularClassSymbol ?: return null
    val entry = enumClass.fir.declarations.filterIsInstance<FirEnumEntry>().singleOrNull { it.name.asString() == name }
        ?: return null
    // Enum entries are singleton values, with the enclosing enum as their expression type.
    return buildPropertyAccessExpression {
        coneTypeOrNull = enumClass.constructType(emptyArray(), false)
        calleeReference = buildResolvedNamedReference {
            this.name = entry.name
            resolvedSymbol = entry.symbol
        }
    }
}

/** Preserve the expected Int type for dimensions and precomputed collection capacities. */
internal fun intLiteral(value: Int) =
    buildLiteralExpression(null, ConstantValueKind.Int, value, setType = true)

internal fun booleanLiteral(value: Boolean) =
    buildLiteralExpression(null, ConstantValueKind.Boolean, value, setType = true)

/**
 * Bind typeOf once for both the entity and its stored property types. Preserve
 * the supplied type arguments and nullability exactly as declared in FIR.
 */
internal fun typeOfExpression(session: FirSession, type: ConeKotlinType): FirExpression? {
    // Bind the unique reified overload before emitting a resolved call without arguments.
    val function = session.topLevelFunctions(KotlinStdlib.typeOf)
        .singleOrNull { it.fir.valueParameters.isEmpty() && it.fir.typeParameters.size == 1 } ?: return null
    return function.call(function.resolvedReturnType, emptyList(), typeArgument = type)
}
