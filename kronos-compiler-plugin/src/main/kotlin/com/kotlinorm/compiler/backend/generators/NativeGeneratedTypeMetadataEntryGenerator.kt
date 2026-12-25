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

package com.kotlinorm.compiler.backend.generators

import com.kotlinorm.compiler.core.ErrorReporter
import com.kotlinorm.compiler.utils.GeneratedRegistryClassId
import com.kotlinorm.compiler.utils.nativeDependencyAggregate
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName

/**
 * Fills a common-source Native registration skeleton with compiler-owned type
 * descriptors. The skeleton is source-visible to downstream KMP modules, so
 * an application can call it explicitly and retain the generated graph at link
 * time without ServiceLoader or resource discovery.
 *
 * ```kotlin
 * initializeKronosMetadata()
 * ```
 *
 * For a generated entry named registerApp, FIR binds the call to the source-visible aggregate
 * `registerAppDependencies()`. Only the current target knows all dependency entry points.
 */
internal object NativeGeneratedTypeMetadataEntryGenerator {
    /**
     * Fill the Native provider skeleton with the factories and descriptors owned by this compilation.
     * Link target dependency entries into the aggregate already referenced by FIR.
     * An absent skeleton is valid only if the module has no metadata roots to publish.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun generate(
        pluginContext: IrPluginContext,
        moduleFragment: IrModuleFragment,
        entryFqName: FqName,
        providerId: String,
        dependencyEntries: List<FqName> = emptyList(),
        roots: GeneratedProviderRoots,
        errorReporter: ErrorReporter
    ) {
        val aggregateName = entryFqName.nativeDependencyAggregate()
        val providerName = FqName(entryFqName.asString() + "Provider")
        val requested = dependencyEntries.toSet() + entryFqName + aggregateName
        // Only top-level declarations can provide registration entry points. Compare short names
        // first so the full module scan need not compute an FQ name for every unrelated function.
        val names = requested.mapTo(mutableSetOf()) { it.shortName() }
        val declarations = moduleFragment.files.asSequence().flatMap { it.declarations.asSequence() }
        val entries = declarations.filterIsInstance<IrSimpleFunction>()
            .filter { it.name in names && it.fqNameWhenAvailable in requested && it.isRegistryEntry() }
            .groupBy { it.fqNameWhenAvailable }
        if (entries[entryFqName]?.singleOrNull() == null) {
            check(roots.isEmpty()) {
                "Native generated metadata entry '$entryFqName' was not found. " +
                    "Include the generated Kotlin registration source in the target compilation."
            }
            return
        }

        val provider = declarations.filterIsInstance<IrClass>().singleOrNull {
            it.name == providerName.shortName() && it.fqNameWhenAvailable == providerName
        } ?: error("Native source provider '$providerName' was not found; regenerate its Kotlin registration source.")
        GeneratedTypeProviderGenerator.fillNativeProvider(
            pluginContext, moduleFragment, provider, providerId, roots, errorReporter
        )
        // Toolchain can emit the entire dependency graph as Kotlin source.
        // Only target-specific entries invisible to common code require linkage here.
        if (dependencyEntries.isEmpty()) return
        val aggregate = entries[aggregateName]?.singleOrNull()
            ?: error("Missing generated Native dependency entry '$aggregateName'")
        addTargetDependencyEntries(pluginContext, aggregate, aggregateName, dependencyEntries, entries)
    }

    /** A dependency may export overloads. Only a registry parameter and a Unit result match the build plugin. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrFunction.isRegistryEntry(): Boolean {
        if (this !is IrSimpleFunction || isSuspend) return false
        val parameter = parameters.singleOrNull() ?: return false
        return parameter.kind == IrParameterKind.Regular && typeParameters.isEmpty() &&
            !parameter.type.isNullable() && parameter.type.classFqName == GeneratedRegistryClassId.asSingleFqName() &&
            returnType.isUnit()
    }

    /**
     * Target-only dependencies are invisible to the common source compilation. Link their
     * registry functions once per target, before local registration can freeze the registry.
     * Preserve the calls already emitted by the common build plugin.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun addTargetDependencyEntries(
        context: IrPluginContext,
        aggregate: IrFunction,
        aggregateName: FqName,
        dependencyEntries: List<FqName>,
        entries: Map<FqName?, List<IrFunction>>
    ) {
        val body = aggregate.body as? IrBlockBody ?: error("Native aggregate '$aggregateName' has no source body")
        // An unrelated overload such as installTargetDependency("debug") does not register metadata.
        val existing = body.statements.filterIsInstance<IrCall>().mapNotNullTo(mutableSetOf()) { call ->
            call.symbol.owner.takeIf { it.isRegistryEntry() }?.fqNameWhenAvailable
        }
        val builder = DeclarationIrBuilder(context, aggregate.symbol)
        // Prefer local entry points. A target dependency may only be visible as a KLIB symbol.
        val calls = dependencyEntries.distinct().filter { it != aggregateName && it !in existing }.map { entry ->
            val symbol = entries[entry]?.singleOrNull()?.symbol
                ?: context.finderForBuiltins().findFunctions(CallableId(entry.parent(), entry.shortName()))
                    .singleOrNull { it.owner.isRegistryEntry() }
                ?: error("Native dependency metadata entry '$entry' was not found in this target compilation")
            builder.irCall(symbol).apply { arguments[0] = builder.irGet(aggregate.parameters.single()) }
        }
        body.statements.addAll(0, calls)
    }
}
