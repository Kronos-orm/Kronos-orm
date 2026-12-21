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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.getPropertyGetter
import org.jetbrains.kotlin.ir.util.getPropertySetter
import org.jetbrains.kotlin.ir.util.getSimpleFunction
import org.jetbrains.kotlin.name.ClassId


/**
 * Resolve required Core declarations in the active compilation.
 *
 * Never cache a resolved IR symbol across plugin contexts. Missing ABI members fail at lookup.
 */

context(context: IrPluginContext)
internal fun requiredClass(classId: ClassId, message: String): IrClassSymbol =
    context.referenceClass(classId) ?: error(message)

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrClassSymbol.requiredConstructor(message: String): IrConstructorSymbol =
    constructors.firstOrNull() ?: error(message)

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrClassSymbol.requiredFunction(name: String, message: String): IrSimpleFunctionSymbol =
    getSimpleFunction(name) ?: error(message)

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrClassSymbol.requiredGetter(name: String, message: String): IrSimpleFunctionSymbol =
    getPropertyGetter(name) ?: error(message)

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrClassSymbol.requiredSetter(name: String, message: String): IrSimpleFunctionSymbol =
    getPropertySetter(name) ?: error(message)

internal fun Collection<IrSimpleFunctionSymbol>.firstRequired(message: String): IrSimpleFunctionSymbol =
    firstOrNull() ?: error(message)
