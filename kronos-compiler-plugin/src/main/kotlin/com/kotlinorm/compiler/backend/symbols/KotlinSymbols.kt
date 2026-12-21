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

import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.utils.PairClassId
import com.kotlinorm.compiler.utils.PairFqName
import com.kotlinorm.compiler.utils.StringClassId
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.isVararg
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Pair class symbol (kotlin.Pair)
 */
context(context: IrPluginContext)
val pairClassSymbol: IrClassSymbol
    get() = requiredClass(PairClassId, "Pair class not found: ${PairFqName.asString()}")

/**
 * Pair constructor symbol
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val pairConstructorSymbol: IrConstructorSymbol
    get() = pairClassSymbol.requiredConstructor("Pair constructor not found")

/**
 * listOf function symbol (kotlin.collections.listOf with vararg)
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val listOfFunctionSymbol: IrSimpleFunctionSymbol
    get() {
        val functions = context.referenceFunctions(
            CallableId(
                FqName("kotlin.collections"),
                null,
                Name.identifier("listOf")
            )
        )
        return functions.first {
            it.owner.parameters.valueParameters.singleOrNull()?.isVararg == true
        }
    }

/**
 * String class symbol
 */
context(context: IrPluginContext)
val stringClassSymbol: IrClassSymbol
    get() = requiredClass(StringClassId, "kotlin.String not found in classpath")

/**
 * kotlin.reflect.typeOf function symbol.
 */
context(context: IrPluginContext)
val typeOfFunctionSymbol: IrSimpleFunctionSymbol
    get() = context.referenceFunctions(
        CallableId(FqName("kotlin.reflect"), null, Name.identifier("typeOf"))
    ).firstRequired("kotlin.reflect.typeOf function not found in classpath")

/**
 * String.plus function symbol
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val stringPlusSymbol: IrSimpleFunctionSymbol
    get() = stringClassSymbol.requiredFunction("plus", "String.plus not found in classpath")
