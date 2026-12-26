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

package com.kotlinorm.compiler

import com.kotlinorm.compiler.backend.generators.buildStaticTypeInfo
import com.kotlinorm.compiler.utils.GeneratedScalarTypeInfoId
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.name.CallableId

/**
 * Resolve just the optional factory against alternative Kotlin declarations in the fixture.
 * Keep the actual built-ins, type substitution, descriptor constructors and IR backend.
 * Every generated expression becomes an executable function body checked by the box.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object ScalarFactoryCompatibilityFixture : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val functions = moduleFragment.files.flatMap { it.declarations }.filterIsInstance<IrSimpleFunction>()
            .associateBy { it.name.asString() }
        val factories = functions.filterKeys { it.startsWith("factory") }.mapValues { it.value.symbol }
        for ((name, function) in functions) {
            if (name.startsWith("readIr")) {
                emitDescriptor(pluginContext, function, fallback = false)
                continue
            }
            if (!name.startsWith("readDescriptor")) continue
            val variant = name.removePrefix("readDescriptor")
            val context = when (variant) {
                "Current" -> pluginContext
                "Missing" -> FactoryLookup(pluginContext, emptyList())
                "Overloaded" -> FactoryLookup(pluginContext, factories.values)
                else -> FactoryLookup(pluginContext, listOf(factories.getValue("factory$variant")))
            }
            emitDescriptor(context, function, variant != "Current")
        }
    }

    private fun emitDescriptor(context: IrPluginContext, function: IrSimpleFunction, fallback: Boolean) {
        val type = function.parameters.single().type
        val builder = DeclarationIrBuilder(context, function.symbol)
        val expression = with(context) { with(builder) { requireNotNull(buildStaticTypeInfo(type)) } }
        if (fallback) check(expression is IrConstructorCall) {
            "Expected the full descriptor constructor in ${function.name}, got ${expression::class}"
        }
        function.body = builder.irBlockBody { +irReturn(expression) }
    }
}

private class FactoryLookup(
    private val original: IrPluginContext,
    private val candidates: Collection<IrSimpleFunctionSymbol>
) : IrPluginContext by original {
    override fun referenceFunctions(callableId: CallableId): Collection<IrSimpleFunctionSymbol> =
        if (callableId == GeneratedScalarTypeInfoId) candidates else original.referenceFunctions(callableId)
}
