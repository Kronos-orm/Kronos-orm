@file:OptIn(KaPlatformInterface::class, KaImplementationDetail::class, KaExperimentalApi::class)
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE", "DEPRECATION")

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

package com.kotlinorm.compiler.fir.ide

import com.intellij.navigation.DirectNavigationProvider
import com.intellij.notebook.editor.BackedVirtualFile
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.testFramework.LightVirtualFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaResolutionScope
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.resolveExtensionFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.idea.KotlinFileType
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFile

/** LSP supplies unshaded PSI, including temporary copies while completing an expression. */
internal fun KtSourceElement.projectionCallbackText(): String? = (this as? KtPsiSourceElement)?.psi?.text

internal fun hasProjectionNavigationHost(source: KtSourceElement? = null): Boolean =
    source is KtPsiSourceElement && source.psi.isValid && !source.psi.project.isDisposed

private val navigation = Key.create<ProjectionNavigation>("kronos.projection.navigation")
private val fieldExpression = Key.create<PsiElement>("kronos.projection.expression")
private val projectionClass = Key.create<ProjectionSource>("kronos.projection.class")

/** Install handlers once per project. A disposed workspace must release its navigation handler. */
@Synchronized
internal fun projectionNavigation(project: Project): ProjectionNavigation =
    project.getUserData(navigation) ?: ProjectionNavigation(project).also {
        Disposer.register(project, it)
        DirectNavigationProvider.EP_NAME.point.registerExtension(it, it)
        project.putUserData(navigation, it)
    }

/**
 * Make the generated declarations visible to the Kotlin analysis session. Go to Definition
 * follows the original SQL expression while Go to Type Definition opens the projection.
 * The application-level provider only handles declarations marked by this project.
 */
internal class ProjectionNavigation(private val project: Project) : DirectNavigationProvider, Disposable {
    private val views = mutableMapOf<String, Path>()
    private var directory: Path? = null

    /**
     * Each edit can have its own analyzer project whose source scopes were frozen before FIR
     * ran. Back the declaration with the query's original file so the workspace index can
     * determine module membership immediately, including in completion copies. The separate
     * PSI text supplies declaration ranges without changing or reindexing the Kotlin source.
     */
    fun view(origin: PsiElement, name: String, source: ProjectionSource, expressions: Map<Name, PsiElement>): KtClass? {
        val original = origin.containingFile.originalFile.virtualFile ?: return null
        val file = object : LightVirtualFile(name, KotlinFileType.INSTANCE, source.initialText), BackedVirtualFile {
            override fun getOriginFile(): VirtualFile = original
        }
        var module = KotlinProjectStructureProvider.getModule(project, origin, null)
        while (module is KaDanglingFileModule) module = module.contextModule
        file.resolveExtensionFileModule = module
        if (!KaResolutionScope.forModule(module).contains(file)) return null
        val view = PsiManager.getInstance(project).findFile(file) as? KtFile ?: return null
        val declaration = view.declarations.singleOrNull() as? KtClass ?: return null
        declaration.putUserData(projectionClass, source)
        for (property in declaration.primaryConstructorParameters) {
            property.putUserData(fieldExpression, expressions[property.nameAsName])
        }
        return declaration
    }

    override fun getNavigationElement(element: PsiElement): PsiElement? {
        if (element.project !== project) return null
        element.getUserData(fieldExpression)?.let { return it.takeIf { source -> source.isValid } }
        if (element !is KtClass) return null
        val text = element.getUserData(projectionClass)?.currentText() ?: return null
        return try {
            val source = element.containingKtFile
            val path = materialize(source.name, text)
            // The server indexes workspace files only. Pair the exact text used for ranges
            // with its disk URI without asking the analyzer to import a temporary file.
            val file = object : LightVirtualFile(source.name, source.fileType, text) {
                override fun getUrl(): String = VfsUtilCore.pathToUrl(FileUtil.toSystemIndependentName(path.toString()))
            }
            val view = PsiManager.getInstance(project).findFile(file) as? KtFile
            view?.declarations?.singleOrNull() as? KtClass
        } catch (_: IOException) {
            // Do not break analysis if the host has no writable temporary directory.
            null
        }
    }

    /**
     * LSP clients cannot open an IntelliJ in-memory file. Materialize a read-only copy
     * only on navigation. A changed projection gets a fresh URI so open tabs stay coherent.
     */
    @Synchronized
    private fun materialize(name: String, text: String): Path = views.getOrPut(text) {
        val root = directory ?: Files.createTempDirectory("kronos-projections-").also { directory = it }
        val path = Files.createTempFile(root, "view-", "-$name")
        Files.write(path, text.toByteArray())
        path.toFile().setReadOnly()
        path
    }

    @Synchronized
    override fun dispose() {
        project.putUserData(navigation, null)
        for (path in views.values) {
            path.toFile().setWritable(true)
            path.toFile().delete()
        }
        views.clear()
        directory?.toFile()?.delete()
    }
}
