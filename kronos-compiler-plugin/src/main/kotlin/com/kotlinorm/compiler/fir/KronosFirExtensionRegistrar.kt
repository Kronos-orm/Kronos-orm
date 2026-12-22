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

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.fir.dsl.condition.KronosConditionCheckersExtension
import com.kotlinorm.compiler.fir.dsl.condition.KronosConditionDiagnostics
import com.kotlinorm.compiler.fir.entity.KronosEntityDeclarationGenerationExtension
import com.kotlinorm.compiler.fir.entity.KronosKPojoCheckersExtension
import com.kotlinorm.compiler.fir.entity.KronosKPojoDiagnostics
import com.kotlinorm.compiler.fir.platform.NativeInitializationExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionCallRefinementExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionCheckersExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionDeclarationGenerationExtension
import com.kotlinorm.compiler.fir.projection.KronosProjectionDiagnostics
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.name.FqName

/**
 * Registers Kronos FIR extensions that expose generated declarations and refined DSL result types.
 */
@OptIn(FirExtensionApiInternals::class)
class KronosFirExtensionRegistrar(private val nativeEntry: FqName? = null) : FirExtensionRegistrar() {
    /**
     * Install diagnostics alongside their checkers, then make entity and projection symbols
     * available to call refinement. Each factory receives the current FIR session so IDE
     * analysis cannot reuse symbols from another project or compilation.
     */
    override fun ExtensionRegistrarContext.configurePlugin() {
        registerDiagnosticContainers(KronosProjectionDiagnostics, KronosConditionDiagnostics, KronosKPojoDiagnostics)
        +::KronosProjectionCheckersExtension
        +::KronosConditionCheckersExtension
        +::KronosKPojoCheckersExtension
        // The refined query return type refers to declarations owned by these generators.
        +::KronosEntityDeclarationGenerationExtension
        +::KronosProjectionDeclarationGenerationExtension
        +::KronosProjectionCallRefinementExtension
        // JVM and IDE sessions without a Native output have no aggregate to bind.
        if (nativeEntry != null) {
            val entry = nativeEntry
            +{ session: FirSession -> NativeInitializationExtension(session, entry) }
        }
    }
}
