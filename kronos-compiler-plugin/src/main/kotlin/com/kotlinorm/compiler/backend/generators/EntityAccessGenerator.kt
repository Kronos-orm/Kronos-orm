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

import com.kotlinorm.compiler.backend.symbols.kPojoClassSymbol
import com.kotlinorm.compiler.backend.utils.dispatchReceiver
import com.kotlinorm.compiler.backend.utils.entityProperties
import com.kotlinorm.compiler.backend.utils.isIgnoredForAll
import com.kotlinorm.compiler.backend.utils.isIgnoredForToMap
import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.utils.KPojoMembers
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irSetField
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.isNullable

/**
 * Emit dynamic field access for properties that cannot use Kotlin getters or setters.
 * For val id, user["id"] reads the stored value. Assigning user["id"] = 1 writes
 * the backing field directly, even though the source property has no setter.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createPropertyGetter(
    irClass: IrClass,
    irFunction: IrFunction,
    exportedOnly: Boolean = false,
): IrBlockBody =
    irBlockBody {
        fun dispatcher() = irGet(irFunction.parameters.dispatchReceiver!!)
        fun nameParam() = irGet(irFunction.parameters.valueParameters.first())
        val branches = irClass.entityProperties
            .filter { it.backingField != null && !it.isDelegated }
            // Unresolved generic storage still follows createToDataMap's export policy.
            .filter { !exportedOnly || (!it.isIgnoredForAll() && !it.isIgnoredForToMap()) }
            .map { prop ->
                irBranch(
                    irEquals(nameParam(), irString(prop.name.asString())),
                    irGetField(dispatcher(), prop.backingField!!)
                )
            }.toMutableList<IrBranch>()
        branches.add(irElseBranch(irNull()))
        +irReturn(
            irWhen(
                context.irBuiltIns.anyNType,
                branches
            )
        )
    }

/** An incomplete FIR layout can only delegate to the virtual KPojo writer. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
internal fun DeclarationIrBuilder.createIndexedSetterFallback(method: IrFunction): IrBlockBody =
    irBlockBody {
        val setter = kPojoClassSymbol.owner.functions.single { it.name == KPojoMembers.set }
        val parameters = method.parameters.valueParameters
        +irCall(setter.symbol).apply {
            arguments[0] = irGet(method.parameters.dispatchReceiver!!)
            arguments[1] = irGet(parameters[1])
            arguments[2] = irGet(parameters[2])
        }
    }

/**
 * Generates: override fun set(name: String, value: Any?) { when(name) { "prop" -> this.prop = value as Type } }
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createPropertySetter(irClass: IrClass, irFunction: IrFunction): IrBlockBody =
    irBlockBody {
        fun dispatcher() = irGet(irFunction.parameters.dispatchReceiver!!)
        fun nameParam() = irGet(irFunction.parameters.valueParameters[0])
        fun valueParam() = irGet(irFunction.parameters.valueParameters[1])
        val branches = irClass.entityProperties
            .filter { it.backingField != null && !it.isDelegated && !it.isConst }
            .map { prop ->
                val fieldType = prop.backingField!!.type
                // SAFE_CAST can produce null even when the physical field type is non-null.
                val castType = if (fieldType.isNullable()) fieldType else fieldType.makeNullable()
                irBranch(
                    irEquals(nameParam(), irString(prop.name.asString())),
                    irSetField(
                        dispatcher(),
                        prop.backingField!!,
                        IrTypeOperatorCallImpl(
                            startOffset, endOffset,
                            castType,
                            IrTypeOperator.SAFE_CAST,
                            castType,
                            valueParam()
                        )
                    )
                )
            }.toMutableList<IrBranch>()
        branches.add(irElseBranch(IrConstImpl.constNull(startOffset, endOffset, context.irBuiltIns.nothingNType)))
        +irWhen(
            context.irBuiltIns.unitType,
            branches
        )
    }
