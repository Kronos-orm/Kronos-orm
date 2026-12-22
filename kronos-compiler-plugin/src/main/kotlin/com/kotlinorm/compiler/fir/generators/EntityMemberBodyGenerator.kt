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

@file:OptIn(org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.resolvers.resolvedEntityStorageType
import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.FirFunctionTarget
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.ExhaustivenessStatus
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.buildArgumentListForErrorCall
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.builder.buildEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.builder.buildUnitExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildVariableAssignment
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenBranch
import org.jetbrains.kotlin.fir.expressions.builder.buildWhenExpression
import org.jetbrains.kotlin.fir.references.builder.buildBackingFieldReference
import org.jetbrains.kotlin.fir.references.builder.buildImplicitThisReference
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.typeContext
import org.jetbrains.kotlin.fir.types.withNullability
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.types.ConstantValueKind
import org.jetbrains.kotlin.types.Variance

/** Look up a Kotlin library helper within its declaring package and overload set. */
internal fun FirSession.topLevelFunctions(id: CallableId) =
    symbolProvider.getTopLevelFunctionSymbols(id.packageName, id.callableName)

/** Build the typed field keys and comments used in generated bodies. */
internal fun stringLiteral(value: String) =
    buildLiteralExpression(null, ConstantValueKind.String, value, setType = true)

/**
 * Generate the dynamic KPojo methods over the entity's physical fields.
 * For example, `user["name"]` reads storage even when `user.name` runs a custom
 * getter. The map export likewise uses stored values and their declaration order.
 *
 * At the resolved class check Kotlin can distinguish a getter that reads field
 * from a computed getter without storage. Only defer if a stored property's type
 * or mapping is still unavailable, since a partial method would silently omit data.
 */
@OptIn(SymbolInternals::class)
internal fun ResolvedEntity.entityMethodBody(method: FirNamedFunction): FirBlock? {
    val body = EntityBodyBuilder(session, owner, method, method.dispatchReceiverType ?: return null)
    return when (method.name) {
        KPojoMembers.get -> body.readByName(dynamicFields ?: return null)
        KPojoMembers.set -> body.writeByName(writableFields ?: return null)
        KPojoMembers.toDataMap -> body.toMap(exportFields ?: return null)
        // Both methods write the same fields. Only the safe reader invokes codecs.
        KPojoMembers.fromMapData, KPojoMembers.safeFromMapData -> generateEntityHydration(
            session, body, hydrationFields ?: return null, decode = method.name == KPojoMembers.safeFromMapData
        )
        else -> null
    }
}

/** Use the narrower explicit field type for both assignment and codec selection. */
internal val FirProperty.storageType: ConeKotlinType
    get() = checkNotNull(resolvedEntityStorageType())

@OptIn(SymbolInternals::class)
internal class EntityBodyBuilder(
    private val session: FirSession,
    private val owner: FirClassSymbol<*>,
    private val method: FirNamedFunction,
    private val receiverType: ConeKotlinType,
) {
    val resultType = method.symbol.resolvedReturnType

    /** Return the value selected by the key-based storage dispatcher. */
    fun readByName(fields: List<FirProperty>) = returning(selectByName(fields, writing = false))

    /** Execute the selected assignment, or leave the entity unchanged for an unknown key. */
    fun writeByName(fields: List<FirProperty>) = buildBlock {
        coneTypeOrNull = resultType
        statements += selectByName(fields, writing = true)
    }

    /** Return a mutable snapshot of the current stored values. */
    fun toMap(fields: List<FirProperty>): FirBlock? {
        val map = session.dataMap(resultType, fields, ::access) ?: return null
        return returning(map)
    }

    /**
     * Refer to the stored field so FIR2IR emits a field read or write.
     * Referencing the property symbol here would dispatch to the accessor, which
     * could transform the returned value or reject a value before it is stored.
     */
    fun access(property: FirProperty) = buildPropertyAccessExpression {
        coneTypeOrNull = property.storageType
        dispatchReceiver = receiver()
        calleeReference = buildBackingFieldReference {
            resolvedSymbol = checkNotNull(property.symbol.backingFieldSymbol)
        }
    }

    /** Read the current entity in a generated member. */
    fun receiver() = buildThisReceiverExpression {
        isImplicit = true
        coneTypeOrNull = receiverType
        calleeReference = buildImplicitThisReference { boundSymbol = owner }
    }

    private fun returning(expression: FirExpression) = buildBlock {
        coneTypeOrNull = resultType
        statements += returnStatement(expression)
    }

    /** Bind an explicit return to the generated KPojo override. */
    fun returnStatement(expression: FirExpression) = buildReturnExpression {
        target = FirFunctionTarget(method.name.asString(), false).also { it.bind(method) }
        result = expression
    }

    /** Read a parameter of the generated override using its bound symbol. */
    fun parameter(index: Int) = buildPropertyAccessExpression {
        val argument = method.valueParameters[index]
        coneTypeOrNull = argument.symbol.resolvedReturnType
        calleeReference = buildResolvedNamedReference {
            name = argument.name
            resolvedSymbol = argument.symbol
        }
    }

    /** The result of as? is nullable even for a non-null storage target. */
    fun safeCastType(property: FirProperty) = property.storageType.withNullability(true, session.typeContext)

    /** Match KPojo.set by casting to the storage type without invoking a custom setter. */
    private fun assignConvertedValue(property: FirProperty) = buildVariableAssignment {
        lValue = access(property)
        val castType = safeCastType(property)
        rValue = buildTypeOperatorCall {
            operation = FirOperation.SAFE_AS
            coneTypeOrNull = castType
            conversionTypeRef = buildResolvedTypeRef { coneType = castType }
            argumentList = intrinsicOperands(parameter(1))
        }
    }

    /**
     * Build a branch per stored field, dispatching on the first argument.
     * Reading an unknown key returns null and writing one does nothing. The
     * read branch uses the actual field type so primitive values can be boxed
     * to the operator's `Any?` return type.
     */
    private fun selectByName(fields: List<FirProperty>, writing: Boolean) = buildWhenExpression {
        usedAsExpression = !writing
        exhaustivenessStatus = ExhaustivenessStatus.ProperlyExhaustive
        coneTypeOrNull = resultType
        for (property in fields) {
            branches += buildWhenBranch(false) {
                condition = buildEqualityOperatorCall {
                    operation = FirOperation.EQ
                    argumentList = intrinsicOperands(parameter(0), stringLiteral(property.name.asString()))
                }
                result = buildBlock {
                    if (writing) {
                        coneTypeOrNull = resultType
                        statements += assignConvertedValue(property)
                    } else {
                        coneTypeOrNull = property.storageType
                        statements += access(property)
                    }
                }
            }
        }
        branches += buildWhenBranch(false) {
            // An unknown property yields null on read and leaves the entity unchanged on write.
            condition = buildElseIfTrueCondition {}
            result = buildBlock {
                coneTypeOrNull = resultType
                statements += if (writing) buildUnitExpression {}
                    else buildLiteralExpression(null, ConstantValueKind.Null, null, setType = true)
            }
        }
    }
}

/**
 * Build `mutableMapOf<String, Any?>("name" to storedName, ...)` with explicit
 * types on both the map and the pairs. This preserves declaration order and
 * makes FIR2IR see the nullable value type even when source fields are primitive.
 */
@OptIn(SymbolInternals::class)
private fun FirSession.dataMap(
    resultType: ConeKotlinType,
    fields: List<FirProperty>,
    access: (FirProperty) -> FirExpression,
): FirExpression? {
    val pair = topLevelFunctions(KotlinStdlib.to)
        .singleOrNull { it.fir.typeParameters.size == 2 && it.fir.valueParameters.size == 1 } ?: return null
    val map = topLevelFunctions(KotlinStdlib.mutableMapOf)
        .singleOrNull { it.fir.valueParameters.singleOrNull()?.isVararg == true } ?: return null
    val types = listOf(builtinTypes.stringType.coneType, builtinTypes.nullableAnyType.coneType)
    fun projections() = types.map { type ->
        buildTypeProjectionWithVariance {
            variance = Variance.INVARIANT
            typeRef = buildResolvedTypeRef { coneType = type }
        }
    }
    val pairType = KotlinStdlib.pair.constructClassLikeType(arrayOf(types.first(), types.last()), false)
    // Bind each constructed pair to the map factory's single vararg parameter.
    val entries = buildVarargArgumentsExpression {
        coneElementTypeOrNull = pairType
        coneTypeOrNull = KotlinStdlib.array.constructClassLikeType(
            arrayOf(ConeKotlinTypeProjectionOut(pairType)), false
        )
        for (property in fields) {
            val key = stringLiteral(property.name.asString())
            val value = access(property)
            arguments += buildFunctionCall {
                coneTypeOrNull = pairType
                explicitReceiver = key
                extensionReceiver = key
                typeArguments.addAll(projections())
                argumentList = buildResolvedArgumentList(
                    buildArgumentList { arguments += value },
                    linkedMapOf(value to pair.fir.valueParameters.single())
                )
                calleeReference = buildResolvedNamedReference {
                    name = pair.name
                    resolvedSymbol = pair
                }
            }
        }
    }
    return buildFunctionCall {
        coneTypeOrNull = resultType
        typeArguments.addAll(projections())
        argumentList = buildResolvedArgumentList(
            buildArgumentList { arguments += entries },
            linkedMapOf(entries to map.fir.valueParameters.single())
        )
        calleeReference = buildResolvedNamedReference {
            name = map.name
            resolvedSymbol = map
        }
    }
}


/**
 * An intrinsic operator has operands but no callable parameters. Keep the operand order in
 * FIR's resolved list that permits unbound arguments, as required by generated-body validation.
 */
internal fun intrinsicOperands(vararg operands: FirExpression) = buildArgumentListForErrorCall(
    buildArgumentList { arguments.addAll(operands) },
    operands.associateWithTo(linkedMapOf()) { null }
)
