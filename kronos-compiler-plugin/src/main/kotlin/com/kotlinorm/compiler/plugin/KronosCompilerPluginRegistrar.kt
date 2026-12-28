/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.compiler.plugin

import com.kotlinorm.compiler.backend.KronosIrGenerationExtension
import com.kotlinorm.compiler.fir.KronosFirExtensionRegistrar
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.compiler.plugin.registerExtension
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar

/**
 * Configure both compiler phases from the same provider mode. Only Native
 * compilations have a generated initialization entry to resolve in FIR.
 */
@OptIn(ExperimentalCompilerApi::class)
class KronosCompilerPluginRegistrar : CompilerPluginRegistrar() {

    override val pluginId: String = "kronos-compiler-plugin"

    override val supportsK2: Boolean = true

    /**
     * Resolve the provider mode once per compilation so both phases agree on module identity.
     * FIR binds a generated Native entry when present. IR needs the complete mode to emit
     * platform registrations even in modules with no query expressions.
     */
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        // An editor analysis session must never install IR or request a Native provider.
        if (System.getProperty("idea.platform.prefix") == "IntelliJServer") {
            FirExtensionRegistrar.registerExtension(languageServerFir())
            return
        }

        val provider = configuration.generatedTypeProviderMode()
        // JVM and metadata-only compilations do not declare a Native initialization entry.
        val nativeEntry = (provider as? GeneratedTypeProviderMode.Native)?.entryFqName
        FirExtensionRegistrar.registerExtension(KronosFirExtensionRegistrar(nativeEntry))

        IrGenerationExtension.registerExtension(
            KronosIrGenerationExtension(
                configuration,
                provider
            )
        )
    }

    /**
     * ILS uses a different FIR ABI from the project compiler. Resolve its registrar only
     * inside the matching server so ordinary builds (including bootstrap) and KEFS can
     * use the original compiler classes without an IDE SDK on their classpath.
     */
    private fun languageServerFir(): FirExtensionRegistrar {
        val compiler = KotlinCompilerVersion.getVersion()
        require(compiler == "2.5.20-dev-6958") { "Unsupported Kotlin LSP compiler: $compiler" }
        return javaClass.classLoader.loadClass("com.kotlinorm.compiler.ils271.fir.KronosFirExtensionRegistrar")
            .asSubclass(FirExtensionRegistrar::class.java)
            .getDeclaredConstructor()
            .newInstance()
    }
}
