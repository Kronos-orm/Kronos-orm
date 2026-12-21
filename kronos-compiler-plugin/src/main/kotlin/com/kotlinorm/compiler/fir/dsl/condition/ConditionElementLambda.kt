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

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.fir.utils.callback
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.FirFunctionTarget
import org.jetbrains.kotlin.fir.declarations.InlineStatus
import org.jetbrains.kotlin.fir.declarations.builder.buildAnonymousFunctionCopy
import org.jetbrains.kotlin.fir.declarations.builder.buildValueParameterCopy
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildBlock
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpressionCopy
import org.jetbrains.kotlin.fir.expressions.builder.buildReturnExpression
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.builder.buildTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.types.Variance

/** Rebind only plain property paths. Copying the inline Boolean lambda in place
 * would invalidate its original return target if a sibling later fails to lower. */
internal class ConditionElementLambda(private val original: FirAnonymousFunctionExpression) {
    private val function = original.anonymousFunction
    private val sourceParameter = function.valueParameters.single()
    private val owner = FirAnonymousFunctionSymbol()
    private val parameter = buildValueParameterCopy(sourceParameter) {
        symbol = FirValueParameterSymbol()
        containingDeclarationSymbol = owner
    }

    /**
     * Copy a property chain whose leaf may be the collection element. Rebind only the original
     * element symbol to the generated parameter, preserving captured properties and their getters.
     * Extension dispatch can have additional receivers and requires a different lowering.
     */
    fun capture(value: FirExpression): FirExpression? {
        if (value is FirLiteralExpression) return value
        val field = value as? FirPropertyAccessExpression ?: return null
        val target = field.callable() ?: return null
        if (target == sourceParameter.symbol) {
            return buildPropertyAccessExpressionCopy(field) {
                calleeReference = buildResolvedNamedReference {
                    source = field.source
                    name = parameter.name
                    resolvedSymbol = parameter.symbol
                }
            }
        }
        val receiver = field.explicitReceiver ?: return field
        // An extension property may also capture a dispatch receiver outside the mapper.
        if (target.fir.receiverParameter != null) return null
        return rebindMember(field, receiver)
    }

    /** Rebuild ordinary property reads with the same receiver for dispatch and source access. */
    private fun rebindMember(field: FirPropertyAccessExpression, receiver: FirExpression): FirExpression? {
        if (field.dispatchReceiver !== receiver) return null
        val rebound = capture(receiver) ?: return null
        return buildPropertyAccessExpressionCopy(field) {
            explicitReceiver = rebound
            dispatchReceiver = rebound
        }
    }

    /**
     * Build a typed mapper callback after the SQL expression resolves. The replacement lambda owns
     * a fresh parameter and return target so a failed sibling or another checker can still use the
     * original Boolean callback. Supply the inferred element type to the Core helper explicitly.
     */
    fun emit(calls: FirRuntimeCalls, origin: FirExpression, args: List<FirExpression>, sql: FirExpression): FirExpression? {
        val helper = calls.resolve(CompiledHelper.MAPPED_CONDITION) ?: return null
        val result = helper.fir.returnTypeRef as? FirResolvedTypeRef ?: return null
        val elementType = parameter.returnTypeRef as? FirResolvedTypeRef ?: return null
        val callbackType = KotlinStdlib.unaryFunction.constructClassLikeType(
            arrayOf(elementType.coneType, result.coneType), false
        )
        // A new return target makes the synthetic body independent of the source lambda.
        val returnTarget = FirFunctionTarget(null, true)
        val callback = buildAnonymousFunctionCopy(function) {
            symbol = owner
            inlineStatus = InlineStatus.NoInline
            invocationKind = null
            controlFlowGraphReference = null
            valueParameters.clear()
            valueParameters += parameter
            returnTypeRef = result
            typeRef = buildResolvedTypeRef { coneType = callbackType }
            body = buildBlock {
                source = sql.source
                coneTypeOrNull = sql.resolvedType
                statements += buildReturnExpression {
                    source = sql.source
                    target = returnTarget
                    this.result = sql
                }
            }
        }
        returnTarget.bind(callback)
        val lambda = buildAnonymousFunctionExpression {
            source = original.source
            anonymousFunction = callback
            isTrailingLambda = true
        }
        val operands = args + lambda
        val raw = buildArgumentList { arguments.addAll(operands) }
        return buildFunctionCall {
            source = origin.source
            coneTypeOrNull = result.coneType
            typeArguments += buildTypeProjectionWithVariance {
                variance = Variance.INVARIANT
                typeRef = elementType
            }
            argumentList = buildResolvedArgumentList(raw, operands.zip(helper.fir.valueParameters).toMap(linkedMapOf()))
            calleeReference = buildResolvedNamedReference {
                source = origin.source
                name = helper.name
                resolvedSymbol = helper
            }
        }
    }
}
