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

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.MappedEntityField
import com.kotlinorm.compiler.fir.utils.isConcreteRuntimeType
import com.kotlinorm.compiler.utils.GET_SAFE_VALUE_PARAMETER_COUNT
import com.kotlinorm.compiler.utils.GetSafeValueId
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.expressions.ExhaustivenessStatus
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.FirVariableAssignmentBuilder
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.builder.buildUnitExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVariableAssignment
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenBranch
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.scopes.FirScope
import org.jetbrains.kotlin.fir.scopes.impl.declaredMemberScope
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.ConstantValueKind
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Generate the equivalent of `if (map.containsKey("name")) this.name = map["name"] as? String`
 * for each mapped field. The safe variant replaces the map read with Kronos's codec call.
 *
 * The guard preserves absent fields and still allows a present null to be assigned.
 * The return cast follows the KPojo contract, where an override returns the same
 * instance through the caller's type parameter. Only the raw map read uses a safe
 * cast. A decoded value must conform to the exact storage type.
 */
internal fun generateEntityHydration(
    session: FirSession,
    body: EntityBodyBuilder,
    fields: List<MappedEntityField>,
    decode: Boolean,
): FirBlock? {
    val mapScope = session.mapScope() ?: return null
    val containsKey = mapScope.singleArgumentFunction(KotlinStdlib.mapContainsKey) ?: return null
    val readValue = mapScope.valueReader(session, body, fields, decode) ?: return null
    // Decoder results must match storage exactly. Only raw values use safe casts.
    val operation = if (decode) FirOperation.AS else FirOperation.SAFE_AS
    return buildBlock {
        coneTypeOrNull = body.resultType
        for (field in fields) {
            val present = containsKey.call(
                session.builtinTypes.booleanType.coneType,
                listOf(stringLiteral(field.property.name.asString())),
                receiver = body.parameter(0)
            )
            val fieldType = if (decode) field.property.storageType else body.safeCastType(field.property)
            statements += assignWhenPresent(session, present) {
                lValue = body.access(field.property)
                // The conversion call belongs inside the branch so absent fields never invoke a codec.
                rValue = readValue(field).castTo(fieldType, operation)
            }
        }
        statements += body.returnStatement(body.receiver().castTo(body.resultType, FirOperation.AS))
    }
}

/** Select the raw Map.get path or the codec path once before visiting the mapped properties. */
private fun FirScope.valueReader(
    session: FirSession,
    body: EntityBodyBuilder,
    fields: List<MappedEntityField>,
    decode: Boolean,
): ((MappedEntityField) -> FirExpression)? {
    if (decode) return session.safeValueReader(body, fields)
    val get = singleArgumentFunction(OperatorNameConventions.GET) ?: return null
    return directMapValue(session, body, get)
}

/** Resolve Map once per generated method so containsKey and get share the same declared scope. */
private fun FirSession.mapScope(): FirScope? {
    val mapClass = symbolProvider.getClassLikeSymbolByClassId(StandardClassIds.Map) as? FirRegularClassSymbol ?: return null
    return declaredMemberScope(mapClass.fir, memberRequiredPhase = FirResolvePhase.STATUS)
}

/**
 * Resolve the decoder and reified type supplier once for the entire safe reader.
 * An unbound property type would produce an unusable typeOf argument, so refuse
 * the method as a whole before attaching any field assignments.
 */
private fun FirSession.safeValueReader(
    body: EntityBodyBuilder,
    fields: List<MappedEntityField>,
): ((MappedEntityField) -> FirExpression)? {
    if (fields.any { !it.property.storageType.isConcreteRuntimeType(this) }) return null
    // Resolve exact overloads before assembling the per-field call expressions.
    val decoder = topLevelFunctions(GetSafeValueId)
        .singleOrNull { it.fir.valueParameters.size == GET_SAFE_VALUE_PARAMETER_COUNT } ?: return null
    val typeOf = topLevelFunctions(KotlinStdlib.typeOf)
        .singleOrNull { it.fir.valueParameters.isEmpty() && it.fir.typeParameters.size == 1 } ?: return null
    return decodedValue(body, decoder, typeOf)
}

/** Map's get and containsKey are declared members. Select a unique unary overload before emitting calls. */
private fun FirScope.singleArgumentFunction(name: Name): FirNamedFunctionSymbol? {
    val candidates = mutableListOf<FirNamedFunctionSymbol>()
    processFunctionsByName(name) { if (it.fir.valueParameters.size == 1) candidates += it }
    return candidates.singleOrNull()
}

/** A statement-shaped FIR when represents an if guard around one assignment. */
private fun assignWhenPresent(
    session: FirSession,
    condition: FirExpression,
    assignment: FirVariableAssignmentBuilder.() -> Unit,
) = buildWhenExpression {
    val unitType = session.builtinTypes.unitType.coneType
    coneTypeOrNull = unitType
    usedAsExpression = false
    exhaustivenessStatus = ExhaustivenessStatus.ProperlyExhaustive
    branches += buildWhenBranch(false) {
        this.condition = condition
        result = buildBlock {
            coneTypeOrNull = unitType
            statements += buildVariableAssignment(assignment)
        }
    }
    branches += buildWhenBranch(false) {
        // Missing keys preserve the current value. An explicit null went through the write branch.
        this.condition = buildElseIfTrueCondition {}
        result = buildBlock {
            coneTypeOrNull = unitType
            statements += buildUnitExpression {}
        }
    }
}

/** Read the present value as Any? before the caller applies the field's safe cast. */
private fun directMapValue(
    session: FirSession,
    body: EntityBodyBuilder,
    get: FirNamedFunctionSymbol,
): (MappedEntityField) -> FirExpression = { field ->
    get.call(
        session.builtinTypes.nullableAnyType.coneType,
        listOf(stringLiteral(field.property.name.asString())),
        receiver = body.parameter(0)
    )
}

/** Decode with the exact property KType and serialization flag passed by the backend mapper. */
private fun decodedValue(
    body: EntityBodyBuilder,
    decoder: FirNamedFunctionSymbol,
    typeOf: FirNamedFunctionSymbol,
): (MappedEntityField) -> FirExpression = { field ->
    val valueType = typeOf.call(typeOf.resolvedReturnType, emptyList(), typeArgument = field.property.storageType)
    decoder.call(
        decoder.resolvedReturnType,
        listOf(
            body.receiver(), valueType, body.parameter(0), stringLiteral(field.property.name.asString()),
            buildLiteralExpression(null, ConstantValueKind.Boolean, field.serialized, setType = true),
        )
    )
}

/**
 * Build a fully resolved call with the original parameter symbols. Calls to
 * generic Map members carry the substituted output type from the caller, and
 * typeOf receives the exact field type as its explicit type argument.
 */
private fun FirNamedFunctionSymbol.call(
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
    // FIR2IR consumes the parameter mapping directly, so preserve declaration order.
    argumentList = buildResolvedArgumentList(
        buildArgumentList { this.arguments.addAll(arguments) },
        arguments.zip(fir.valueParameters).toMap(linkedMapOf())
    )
    calleeReference = buildResolvedNamedReference {
        name = this@call.name
        resolvedSymbol = this@call
    }
}

/** Represent the cast directly, preserving its nullable result in FIR2IR. */
private fun FirExpression.castTo(type: ConeKotlinType, cast: FirOperation) = buildTypeOperatorCall {
    operation = cast
    coneTypeOrNull = type
    conversionTypeRef = buildResolvedTypeRef { coneType = type }
    argumentList = intrinsicOperands(this@castTo)
}
