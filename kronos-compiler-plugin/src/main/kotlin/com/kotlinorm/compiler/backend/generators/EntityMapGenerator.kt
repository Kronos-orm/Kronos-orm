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

import com.kotlinorm.compiler.backend.symbols.getSafeValueSymbol
import com.kotlinorm.compiler.backend.symbols.pairClassSymbol
import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.backend.utils.dispatchReceiver
import com.kotlinorm.compiler.backend.utils.entityProperties
import com.kotlinorm.compiler.backend.utils.invoke
import com.kotlinorm.compiler.backend.utils.isIgnoredForAll
import com.kotlinorm.compiler.backend.utils.isIgnoredForFromMap
import com.kotlinorm.compiler.backend.utils.isIgnoredForToMap
import com.kotlinorm.compiler.backend.utils.isSerialized
import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irSetField
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.getSimpleFunction
import org.jetbrains.kotlin.ir.util.isVararg

/**
 * User(id = 1).toDataMap() produces mutableMapOf("id" to 1).
 * Direction-specific @Ignore policies are applied before building each pair.
 * Serialization belongs to the storage codec and is not performed on export.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createToDataMap(irClass: IrClass, irFunction: IrFunction): IrBlockBody =
    irBlockBody {
        fun dispatcher() = irGet(irFunction.parameters.dispatchReceiver!!)
        val entries: List<IrExpression> = irClass.entityProperties
            .filter { it.backingField != null && !it.isDelegated && !it.isIgnoredForAll() && !it.isIgnoredForToMap() }
            .map { prop ->
                buildPairOf(irString(prop.name.asString()), irGetField(dispatcher(), prop.backingField!!))
            }.toList()
        +irReturn(buildMutableMapOf(context.irBuiltIns.stringType, context.irBuiltIns.anyNType, entries))
    }

/** Direct hydration keeps the source map value when it fits the field and yields null otherwise. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createFromMapData(irClass: IrClass, irFunction: IrFunction): IrBlockBody {
    val get = context.irBuiltIns.mapClass.getSimpleFunction("get")!!
    return hydratePresentFields(irClass, irFunction) { property ->
        val value = irCall(get).apply {
            type = context.irBuiltIns.anyNType
            dispatchReceiver = irGet(irFunction.parameters.valueParameters.first())
            arguments[1] = irString(property.name.asString())
        }
        val castType = property.backingField!!.type.makeNullable()
        IrTypeOperatorCallImpl(startOffset, endOffset, castType, IrTypeOperator.SAFE_CAST, castType, value)
    }
}

/**
 * Decode each present map entry using the declared property type and serialization policy.
 * The shared hydration loop checks key presence before reading, so a missing key leaves
 * the current property intact while an explicit null reaches the decoder.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
fun DeclarationIrBuilder.createSafeFromMapData(irClass: IrClass, irFunction: IrFunction): IrBlockBody =
    hydratePresentFields(irClass, irFunction) { property ->
        val fieldType = property.backingField!!.type
        // getSafeValue is a top-level function. The entity is its first regular argument.
        val decoded = getSafeValueSymbol(
            this,
            irGet(irFunction.parameters.dispatchReceiver!!),
            irCall(typeOfFunctionSymbol).apply { typeArguments[0] = fieldType },
            irGet(irFunction.parameters.valueParameters.first()),
            irString(property.name.asString()),
            irBoolean(property.isSerialized()),
        )
        IrTypeOperatorCallImpl(startOffset, endOffset, fieldType, IrTypeOperator.CAST, fieldType, decoded)
    }

/**
 * A missing key preserves the existing value, while an explicit null is assigned.
 * Keep the read inside the containsKey branch so missing keys never invoke a codec.
 *
 *     if (data.containsKey("id")) this.id = readValue(data, "id")
 *     return this
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun DeclarationIrBuilder.hydratePresentFields(
    irClass: IrClass,
    irFunction: IrFunction,
    readValue: IrBuilderWithScope.(IrProperty) -> IrExpression,
): IrBlockBody = irBlockBody {
    val containsKey = context.irBuiltIns.mapClass.getSimpleFunction(KotlinStdlib.mapContainsKey.asString())!!
    fun dispatcher() = irGet(irFunction.parameters.dispatchReceiver!!)
    for (property in irClass.entityProperties) {
        val field = property.backingField ?: continue
        if (property.isConst || property.isDelegated || property.isIgnoredForAll() || property.isIgnoredForFromMap()) continue
        val present = irCall(containsKey).apply {
            dispatchReceiver = irGet(irFunction.parameters.valueParameters.first())
            arguments[1] = irString(property.name.asString())
        }
        +irIfThen(context.irBuiltIns.unitType, present, irSetField(dispatcher(), field, readValue(property)))
    }
    +irReturn(dispatcher())
}

/**
 * Build the map through Kotlin's vararg overload so fields are inserted in model order. Give the pair
 * vararg and the returned mutable map their exact type arguments.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrBuilderWithScope.buildMutableMapOf(
    keyType: org.jetbrains.kotlin.ir.types.IrType,
    valueType: org.jetbrains.kotlin.ir.types.IrType,
    pairs: List<IrExpression>
): IrExpression {
    val mutableMapOfFunctions = context.referenceFunctions(KotlinStdlib.mutableMapOf)
    val mutableMapOfSymbol = mutableMapOfFunctions.first {
        it.owner.parameters.valueParameters.singleOrNull()?.isVararg == true
    }
    val pairType = pairClassSymbol.typeWith(keyType, valueType)
    return irCall(mutableMapOfSymbol).apply {
        type = context.irBuiltIns.mutableMapClass.typeWith(keyType, valueType)
        typeArguments[0] = keyType
        typeArguments[1] = valueType
        arguments[0] = irVararg(pairType, pairs)
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun IrBuilderWithScope.buildPairOf(first: IrExpression, second: IrExpression): IrExpression {
    val pairConstructor = pairClassSymbol.constructors.first()
    return irCall(pairConstructor).apply {
        type = pairClassSymbol.typeWith(context.irBuiltIns.stringType, context.irBuiltIns.anyNType)
        typeArguments[0] = context.irBuiltIns.stringType
        typeArguments[1] = context.irBuiltIns.anyNType
        arguments[0] = first
        arguments[1] = second
    }
}
