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

import com.kotlinorm.compiler.fir.projection.KronosProjectionGeneratedDeclarationKey
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import org.jetbrains.kotlin.descriptors.impl.MutablePackageFragmentDescriptor
import org.jetbrains.kotlin.fir.backend.FirMetadataSource
import org.jetbrains.kotlin.fir.builder.buildPackageDirective
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.builder.buildFile
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.moduleDescriptor
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI

/**
 * Input: the source file containing the select and its generated class.
 * Output: a per-source file for incremental registration, or the source-visible Native anchor.
 */
internal class ProjectionOutputFiles(private val nativeProjectionAnchorName: String?) {
    private lateinit var module: IrModuleFragment
    private val projectionFilesBySourceEntry = linkedMapOf<String, IrFile>()

    private var nativeAnchor: IrFile? = null
    private val sourceFiles = mutableMapOf<FirFileSymbol, IrFile>()

    /**
     * Resolve output ownership once per module, before adding synthetic files.
     * Generated files can lack FIR metadata, so index them independently of source symbols.
     * Preserve the first match if a source entry already has an output file.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun attach(fragment: IrModuleFragment) {
        module = fragment
        for (file in fragment.files) {
            if (file.packageFqName == GeneratedProjectionPackageFqName) {
                indexOutput(file)
            }
            val source = (file.metadata as? FirMetadataSource.File)?.fir ?: continue
            sourceFiles[source.symbol] = file
        }
    }

    /** JVM tracks source entries. Native routes every projection to a single visible anchor. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun indexOutput(file: IrFile) {
        val name = nativeProjectionAnchorName
        if (name == null) {
            projectionFilesBySourceEntry.putIfAbsent(file.fileEntry.name, file)
        } else if (nativeAnchor == null && file.declarations.any { it is IrClass && it.name.asString() == name }) {
            nativeAnchor = file
        }
    }

    /** FIR symbols distinguish same-named files in different packages and source sets. */
    fun sourceOf(queryFile: FirFileSymbol): IrFile? = sourceFiles[queryFile]

    /**
     * Use the Native projection anchor when the compilation supplies one. Otherwise cache a generated
     * IR file for the original source entry so generated classes share its incremental output
     * ownership.
     */
    fun forSource(sourceFile: IrFile): IrFile {
        if (nativeProjectionAnchorName != null) {
            return nativeAnchor ?: error("Missing source-visible Native projection anchor: $nativeProjectionAnchorName")
        }
        return projectionFilesBySourceEntry.getOrPut(sourceFile.fileEntry.name) {
            createProjectionFile(sourceFile)
        }
    }

    /**
     * Build the IR file that owns projections from this source. Keep a distinct package declaration
     * while retaining the source entry and module association used by backend output tracking.
     */
    private fun createProjectionFile(sourceFile: IrFile): IrFile {
        val fileEntry = sourceFile.fileEntry
        val packageFragment = MutablePackageFragmentDescriptor(sourceFile.moduleDescriptor, GeneratedProjectionPackageFqName)
        return IrFileImpl(
            fileEntry = fileEntry,
            packageFragmentDescriptor = packageFragment,
            module = this.module
        ).also { file ->
            // The metadata registrar needs a FIR container in the generated class's package.
            // Keep JVM's per-source ownership without borrowing the source package's FIR file.
            val source = (sourceFile.metadata as FirMetadataSource.File).fir
            file.metadata = FirMetadataSource.File(buildFile {
                moduleData = source.moduleData
                origin = FirDeclarationOrigin.Plugin(KronosProjectionGeneratedDeclarationKey)
                resolvePhase = FirResolvePhase.BODY_RESOLVE
                packageDirective = buildPackageDirective { packageFqName = GeneratedProjectionPackageFqName }
                name = source.name
                this.sourceFile = source.sourceFile
                sourceFileLinesMapping = source.sourceFileLinesMapping
            })
            module.files += file
        }
    }
}
