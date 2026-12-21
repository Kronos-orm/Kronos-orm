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

package com.kotlinorm.compiler.backend

import com.kotlinorm.compiler.backend.generators.GeneratedProviderRoots
import com.kotlinorm.compiler.backend.generators.GeneratedTypeProviderGenerator
import com.kotlinorm.compiler.backend.generators.NativeGeneratedTypeMetadataEntryGenerator
import com.kotlinorm.compiler.backend.transformers.KronosModuleTransformer
import com.kotlinorm.compiler.backend.transformers.KronosProjectionIrTransformer
import com.kotlinorm.compiler.core.ErrorReporter
import com.kotlinorm.compiler.plugin.GeneratedTypeProviderMode
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.KTableForConditionClassId
import com.kotlinorm.compiler.utils.KTableForInsertSelectClassId
import com.kotlinorm.compiler.utils.KTableForReferenceClassId
import com.kotlinorm.compiler.utils.KTableForSelectClassId
import com.kotlinorm.compiler.utils.KTableForSetClassId
import com.kotlinorm.compiler.utils.KTableForSortClassId
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * IR generation extension for the Kronos compiler plugin
 *
 * This is the main entry point for IR transformations
 */
internal class KronosIrGenerationExtension(
    private val configuration: CompilerConfiguration,
    private val generatedTypeProvider: GeneratedTypeProviderMode
) : IrGenerationExtension {

    /**
     * Run backend work once the Kronos runtime symbols are available. Materialize entities and
     * projections before collecting providers, because generated projections can contribute their own
     * factory and type metadata. JVM providers use the configured output identity; Native fills the
     * target's existing registration entry.
     */
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        println("[Kronos] Kronos compiler plugin K2 initialized")

        // A project can apply the Gradle plugin to a Native compilation before the
        // staged common runtime exposes the KPojo and DSL contracts on that classpath.
        // There is no Kronos source to transform in that case; a complete Native
        // consumer runtime still resolves this symbol and follows the normal path.
        if (!pluginContext.hasKronosRuntime()) return

        if (generatedTypeProvider == GeneratedTypeProviderMode.Missing) {
            error("Missing compiler option 'generated-provider-id'. " +
                "JVM and Android compilations must configure a generated type provider.")
        }

        // Entity storage and projection classes are required even in provider-free compilations.
        val roots = prepareDeclarations(moduleFragment, pluginContext)
        val reporter = ErrorReporter(configuration)
        when (val provider = generatedTypeProvider) {
            is GeneratedTypeProviderMode.Enabled -> GeneratedTypeProviderGenerator.generate(
                pluginContext, moduleFragment, roots, provider.configuration, provider.useSourceFragments, reporter
            )
            is GeneratedTypeProviderMode.Native -> NativeGeneratedTypeMetadataEntryGenerator.generate(
                pluginContext, moduleFragment, provider.entryFqName, provider.id,
                provider.dependencyEntries, roots, reporter
            )
            GeneratedTypeProviderMode.Disabled, GeneratedTypeProviderMode.Missing -> Unit
        }
    }

    /**
     * Materialize projection classes after ordinary source classes. Until this point a query
     * may refer to a lazy FIR symbol. Only its final IR class can own a construction factory.
     * Keep query type ownership attached to the source that called the terminal.
     */
    private fun prepareDeclarations(module: IrModuleFragment, context: IrPluginContext): GeneratedProviderRoots {
        val entities = KronosModuleTransformer(context)
        module.transform(entities, null)

        // Native stores projections in the file that owns the generated target anchor.
        val native = generatedTypeProvider as? GeneratedTypeProviderMode.Native
        val anchor = native?.entryFqName?.shortName()?.asString()?.plus("ProjectionMetadataAnchor")
        val projections = KronosProjectionIrTransformer(context, anchor)
        module.transform(projections, null)
        return GeneratedProviderRoots(
            entities.kPojoClasses + projections.projectionClasses,
            entities.enumClasses,
            entities.queryTypes,
            entities.queryTypesByFile,
        )
    }
}

private val kronosRuntimeClassIds = listOf(
    KPojoClassId,
    KTableForSelectClassId,
    KTableForInsertSelectClassId,
    KTableForSetClassId,
    KTableForConditionClassId,
    KTableForSortClassId,
    KTableForReferenceClassId
)

@Suppress("DEPRECATION")
private fun IrPluginContext.hasKronosRuntime(): Boolean =
    kronosRuntimeClassIds.all { referenceClass(it) != null }
