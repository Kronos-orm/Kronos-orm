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

package com.kotlinorm.compiler.backend.symbols

import com.kotlinorm.compiler.utils.EnumFactoryFqName
import com.kotlinorm.compiler.utils.GeneratedTypeProviderFqName
import com.kotlinorm.compiler.utils.GeneratedTypeRegistrarFqName
import com.kotlinorm.compiler.utils.KPojoFactoryFqName
import com.kotlinorm.compiler.utils.StaticContainerKindClassId
import com.kotlinorm.compiler.utils.StaticContainerKindFqName
import com.kotlinorm.compiler.utils.StaticTypeArgumentClassId
import com.kotlinorm.compiler.utils.StaticTypeArgumentFqName
import com.kotlinorm.compiler.utils.StaticTypeInfoClassId
import com.kotlinorm.compiler.utils.StaticTypeInfoFqName
import com.kotlinorm.compiler.utils.StaticTypeMetadataRegistryClassId
import com.kotlinorm.compiler.utils.StaticTypeMetadataRegistryFqName
import com.kotlinorm.compiler.utils.StaticTypeRefClassId
import com.kotlinorm.compiler.utils.StaticTypeRefFqName
import com.kotlinorm.compiler.utils.StaticTypeVarianceClassId
import com.kotlinorm.compiler.utils.StaticTypeVarianceFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.name.ClassId


/**
 * Generated type provider and registrar symbols.
 */
context(context: IrPluginContext)
val generatedTypeProviderSymbol: IrClassSymbol
    get() = requiredClass(
        ClassId.topLevel(GeneratedTypeProviderFqName),
        "GeneratedTypeProvider interface not found: ${GeneratedTypeProviderFqName.asString()}"
    )

context(context: IrPluginContext)
val generatedTypeRegistrarSymbol: IrClassSymbol
    get() = requiredClass(
        ClassId.topLevel(GeneratedTypeRegistrarFqName),
        "GeneratedTypeRegistrar interface not found: ${GeneratedTypeRegistrarFqName.asString()}"
    )

context(context: IrPluginContext)
val kPojoFactorySymbol: IrClassSymbol
    get() = requiredClass(
        ClassId.topLevel(KPojoFactoryFqName),
        "KPojoFactory interface not found: ${KPojoFactoryFqName.asString()}"
    )

context(context: IrPluginContext)
val enumFactorySymbol: IrClassSymbol
    get() = requiredClass(
        ClassId.topLevel(EnumFactoryFqName),
        "EnumFactory interface not found: ${EnumFactoryFqName.asString()}"
    )

/**
 * Static type metadata symbols emitted into generated Field construction.
 */
context(context: IrPluginContext)
val staticTypeInfoClassSymbol: IrClassSymbol
    get() = requiredClass(
        StaticTypeInfoClassId,
        "StaticTypeInfo class not found: ${StaticTypeInfoFqName.asString()}"
    )

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val staticTypeInfoConstructorSymbol: IrConstructorSymbol
    get() = staticTypeInfoClassSymbol.requiredConstructor("StaticTypeInfo constructor not found")

context(context: IrPluginContext)
val staticTypeRefClassSymbol: IrClassSymbol
    get() = requiredClass(
        StaticTypeRefClassId,
        "StaticTypeRef class not found: ${StaticTypeRefFqName.asString()}"
    )

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val staticTypeRefConstructorSymbol: IrConstructorSymbol
    get() = staticTypeRefClassSymbol.requiredConstructor("StaticTypeRef constructor not found")

context(context: IrPluginContext)
val staticTypeArgumentClassSymbol: IrClassSymbol
    get() = requiredClass(
        StaticTypeArgumentClassId,
        "StaticTypeArgument class not found: ${StaticTypeArgumentFqName.asString()}"
    )

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val staticTypeArgumentConstructorSymbol: IrConstructorSymbol
    get() = staticTypeArgumentClassSymbol.requiredConstructor("StaticTypeArgument constructor not found")

context(context: IrPluginContext)
val staticTypeVarianceSymbol: IrClassSymbol
    get() = requiredClass(
        StaticTypeVarianceClassId,
        "StaticTypeVariance enum not found: ${StaticTypeVarianceFqName.asString()}"
    )

context(context: IrPluginContext)
val staticContainerKindSymbol: IrClassSymbol
    get() = requiredClass(
        StaticContainerKindClassId,
        "StaticContainerKind enum not found: ${StaticContainerKindFqName.asString()}"
    )

context(context: IrPluginContext)
val staticTypeMetadataRegistryClassSymbol: IrClassSymbol
    get() = requiredClass(
        StaticTypeMetadataRegistryClassId,
        "StaticTypeMetadataRegistry class not found: ${StaticTypeMetadataRegistryFqName.asString()}"
    )

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val registerGeneratedTypeMetadataSymbol: IrSimpleFunctionSymbol
    get() = staticTypeMetadataRegistryClassSymbol.requiredFunction(
        "registerGeneratedTypeMetadata",
        "StaticTypeMetadataRegistry.registerGeneratedTypeMetadata method not found"
    )
