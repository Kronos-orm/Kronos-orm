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

import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

/** Fail the resolvedEntityMembers box test if a missing FIR implementation would otherwise be masked by IR. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object EntityImplementationVerifier : IrGenerationExtension {
    /**
     * Inspect the class immediately after FIR2IR. The fixture has unrelated overloads.
     * Compare against the complete contract so missing declarations, fake overrides and
     * partially generated members cannot pass just because a particular call is unused.
     */
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val remaining = mutableSetOf(
            "LateRow", "NestedRow", "LocalRow", "ExplicitRow", "SingleRow", "EnumRow", "IndexedRow"
        )
        // Function bodies can contain classes absent from the package's declaration list.
        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrClass && remaining.remove(element.name.asString())) {
                    verifyContract(element)
                }
                element.acceptChildrenVoid(this)
            }
        })
        check(remaining.isEmpty()) { "Missing FIR2IR fixture classes: $remaining" }
    }

    /**
     * Check signatures as well as names. IndexedRow's source get(Int) has
     * a body even if the plugin forgot to supply get(String). Require real
     * initializers for every metadata property, including unused strategies.
     */
    private fun verifyContract(row: IrClass) {
        val implemented = row.declarations.filterIsInstance<IrSimpleFunction>()
            .filter { method ->
                val expected = KPojoMembers.parameterClassIds[method.name] ?: return@filter false
                val arguments = method.parameters.filter { it.kind == IrParameterKind.Regular }
                method.body != null && arguments.map { it.type.classFqName } == expected.map { it.asSingleFqName() }
            }.map { it.name }
        val initialized = row.declarations.filterIsInstance<IrProperty>()
            .filter { it.backingField?.initializer != null }.map { it.name }

        // The fixture intentionally exercises both kinds of generated declaration.
        val missingMethods = KPojoMembers.methods - implemented.toSet()
        val missingProperties = entityMetadataNames - initialized.toSet()
        check(missingMethods.isEmpty() && missingProperties.isEmpty()) {
            "Missing on ${row.name} before Kronos IR: methods=$missingMethods, properties=$missingProperties"
        }
    }
}
