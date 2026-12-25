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

@file:Suppress("DEPRECATION")

package com.kotlinorm.compiler.backend.generators

import com.kotlinorm.compiler.backend.symbols.fieldConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.kronosCommonStrategyConstructorSymbol
import com.kotlinorm.compiler.backend.symbols.kronosObjectSymbol
import com.kotlinorm.compiler.backend.utils.entityProperties
import com.kotlinorm.compiler.utils.EntityStrategy
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irExprBody
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.isAnnotation

/**
 * @LogicDelete on a property supplies the field for __logicDelete.
 * The class-level @LogicDelete(false) disables it even if a property enables it.
 * Without either override the generated initializer reads Kronos.logicDeleteStrategy.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
internal fun DeclarationIrBuilder.createKronosSpecialField(irClass: IrClass, strategy: EntityStrategy): IrExpressionBody =
    irExprBody(buildKronosSpecialField(irClass, strategy))

/**
 * Resolve a model's configured strategy and the field it targets, then construct the strategy with
 * that field's generated metadata. Return the disabled strategy when neither a field annotation nor a
 * global default applies.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrBuilderWithScope.buildKronosSpecialField(irClass: IrClass, strategy: EntityStrategy): IrExpression {
    val annotationFqName = strategy.annotation
    if (irClass.annotations.firstOrNull { it.isAnnotation(annotationFqName) }.explicitlyDisabled()) {
        return irCall(kronosCommonStrategyConstructorSymbol).apply {
            arguments[0] = irBoolean(false)
            arguments[1] = irCall(fieldConstructorSymbol).apply {
                arguments[0] = irString("")
                arguments[1] = irString("")
            }
        }
    }

    val prop = irClass.entityProperties.firstOrNull { it.hasAnnotation(annotationFqName) }
    if (prop != null) {
        val annotation = prop.annotations.firstOrNull { it.isAnnotation(annotationFqName) }
        val fieldExpr = buildFieldFromProperty(prop, irClass)
        return irCall(kronosCommonStrategyConstructorSymbol).apply {
            arguments[0] = irBoolean(!annotation.explicitlyDisabled())
            arguments[1] = fieldExpr
        }
    }

    // No annotated property — return the global default from Kronos object
    val getter = kronosObjectSymbol.owner.declarations
        .filterIsInstance<IrProperty>()
        .first { it.name == strategy.defaultProperty }
        .getter ?: error("Kronos.${strategy.defaultProperty} getter is missing")
    return irCall(getter.symbol).apply {
        dispatchReceiver = irGetObject(kronosObjectSymbol)
    }
}

private fun IrConstructorCall?.explicitlyDisabled(): Boolean =
    (this?.arguments?.getOrNull(0) as? IrConst)?.value == false
