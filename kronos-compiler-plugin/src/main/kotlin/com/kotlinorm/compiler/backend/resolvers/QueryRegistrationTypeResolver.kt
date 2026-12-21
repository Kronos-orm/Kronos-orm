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

package com.kotlinorm.compiler.backend.resolvers

import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.utils.resolveQueryTarget
import com.kotlinorm.compiler.utils.targetTypeInfoParameter
import com.kotlinorm.compiler.utils.targetTypeParameter
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.name.Name

/**
 * Bind the target selected by the FIR descriptor rules to the platform's own type symbols.
 * A query can refer to a lazy projection or a class in another compilation unit, so preserve
 * the original IrType and its file ownership instead of rebuilding it from a classifier name.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrFunctionAccessExpression.registrationType(pluginContext: IrPluginContext): IrType? {
    val call = this
    val function = call.symbol.owner
    val index = function.regularParameterIndex(targetTypeInfoParameter)
    if (index < 0) return null
    val descriptor = call.arguments[index] ?: return null
    // Direct tasks contribute only for constructed descriptors, not arbitrary user values.
    if (call is IrConstructorCall && descriptor !is IrConstructorCall) return null
    val targetIndex = function.regularParameterIndex(targetTypeParameter)
    val type: IrType = resolveQueryTarget(
        terminal = if (call is IrCall) function.name else null,
        explicit = if (targetIndex < 0) null else call.arguments[targetIndex],
        typeOfTarget = { it.explicitTypeOfTarget(pluginContext) },
        resultArgument = { name ->
            call.typeArguments.getOrNull(function.typeParameters.indexOfFirst { it.name == name })
        },
        nullable = { it.makeNullable() },
    ) ?: return null
    // An inline facade's T has no concrete registration owner before inlining.
    return type.takeUnless { it.containsTypeParameter() }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private fun IrExpression.explicitTypeOfTarget(pluginContext: IrPluginContext): IrType? {
    val call = this as? IrCall ?: return null
    if (call.symbol != with(pluginContext) { typeOfFunctionSymbol }) return null
    return call.typeArguments.singleOrNull()
}

private fun IrType.containsTypeParameter(): Boolean {
    val simpleType = this as? IrSimpleType ?: return true
    if (simpleType.classifier is IrTypeParameterSymbol) return true
    return simpleType.arguments
        .filterIsInstance<IrTypeProjection>()
        .any { it.type.containsTypeParameter() }
}

private fun IrFunction.regularParameterIndex(name: Name): Int =
    parameters.indexOfFirst { it.kind == IrParameterKind.Regular && it.name == name }
