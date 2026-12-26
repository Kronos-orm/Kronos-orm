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

import com.kotlinorm.compiler.backend.transformers.ImmediateSelections
import com.kotlinorm.compiler.backend.transformers.StaticQueryTypeLowering
import com.kotlinorm.compiler.utils.GeneratedScalarTypeInfoId
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.SelectPackageFqName
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Exercise the real selector and terminal IR from inline functions, which production correctly
 * leaves in the caller. A partial runtime must not publish a type holder for a rejected call.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object SelectorAbiFixture : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        // Generated companions can share the physical source path with the original file.
        val file = moduleFragment.files.single { candidate ->
            candidate.declarations.any { it is IrSimpleFunction && it.name.asString() == "selectReading" }
        }
        val functions = file.declarations.filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        val entity = functions.getValue("selectReading").site(file, "select")
        val typed = functions.getValue("selectExplicitType").site(file, "select")
        val first = functions.getValue("firstReading").site(file, "firstOrNull")
        val list = functions.getValue("allReadings").site(file, "toList")
        val selectWithType = CallableId(SelectPackageFqName, Name.identifier("selectWithType"))
        val lowered = entity.lower(pluginContext) as IrCall
        check(lowered.symbol.owner.name == selectWithType.callableName)
        check(lowered.arguments[0] === entity.call.arguments[0])
        typed.expectFallback(pluginContext)
        entity.expectFallback(SelectorRuntime(pluginContext, selectWithType))
        val variants = functions.filterKeys { it.startsWith("alternative") }
        check(variants.isNotEmpty())
        for (candidate in variants.values) {
            entity.expectFallback(SelectorRuntime(pluginContext, selectWithType, listOf(candidate.symbol)))
        }

        check(first.lower(pluginContext) != null && list.lower(pluginContext) != null)
        first.expectFallback(SelectorRuntime(pluginContext, missingOwner = KSelectableClassId))
        list.expectFallback(SelectorRuntime(pluginContext, missingOwner = SelectClauseClassId))
        val noDescriptors = SelectorRuntime(pluginContext, GeneratedScalarTypeInfoId)
        first.expectFallback(noDescriptors)
        list.expectFallback(noDescriptors)
    }

    private fun IrSimpleFunction.site(file: IrFile, name: String): QuerySite {
        val matches = mutableListOf<IrCall>()
        requireNotNull(body).acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrCall && element.symbol.owner.name.asString() == name) matches += element
                element.acceptChildrenVoid(this)
            }
        })
        return QuerySite(file, this, matches.single())
    }

    private class QuerySite(val file: IrFile, val owner: IrSimpleFunction, val call: IrCall) {
        fun lower(context: IrPluginContext) =
            StaticQueryTypeLowering(context, ImmediateSelections(context)).lower(file, call, owner.symbol)

        fun expectFallback(context: IrPluginContext) {
            val before = file.declarations.toList()
            val lowering = StaticQueryTypeLowering(context, ImmediateSelections(context))
            check(lowering.lower(file, call, owner.symbol) == null) { "Unexpected rewrite of ${owner.name}" }
            lowering.finish(file)
            check(file.declarations == before) { "Incomplete type holder for ${owner.name}" }
        }
    }
}

private class SelectorRuntime(
    private val original: IrPluginContext,
    private val selector: CallableId? = null,
    private val alternatives: Collection<IrSimpleFunctionSymbol> = emptyList(),
    private val missingOwner: ClassId? = null
) : IrPluginContext by original {
    override fun referenceClass(classId: ClassId): IrClassSymbol? =
        if (classId == missingOwner) null else original.referenceClass(classId)

    override fun referenceFunctions(callableId: CallableId): Collection<IrSimpleFunctionSymbol> =
        if (callableId == selector) alternatives else original.referenceFunctions(callableId)
}
