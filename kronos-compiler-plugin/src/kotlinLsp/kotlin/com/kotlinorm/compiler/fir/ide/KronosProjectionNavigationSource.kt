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
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.fir.projectStructure.KaFirResolveExtensionGeneratedFilesScope
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinModuleStateModificationKind
import org.jetbrains.kotlin.analysis.api.platform.modification.publishModuleStateModificationEvent
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaResolutionScope
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinContentScopeRefiner
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.resolveExtensionFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** LSP supplies unshaded PSI, including temporary copies while completing an expression. */
internal fun KtSourceElement.projectionCallbackText(): String? = (this as? KtPsiSourceElement)?.psi?.text

internal fun hasProjectionNavigationHost(source: KtSourceElement? = null): Boolean =
    source is KtPsiSourceElement && source.psi.isValid && !source.psi.project.isDisposed

private val navigation = Key.create<ProjectionNavigation>("kronos.projection.navigation")
private val fieldExpression = Key.create<PsiElement>("kronos.projection.expression")
private val projectionClass = Key.create<Boolean>("kronos.projection.class")

/** Install handlers once per project. A disposed workspace must release both extension points. */
@Synchronized
internal fun projectionNavigation(project: Project): ProjectionNavigation =
    project.getUserData(navigation) ?: ProjectionNavigation(project).also {
        Disposer.register(project, it)
        KotlinContentScopeRefiner.EP_NAME.getPoint(project).registerExtension(it, it)
        DirectNavigationProvider.EP_NAME.point.registerExtension(it, it)
        project.putUserData(navigation, it)
    }

/**
 * Make the generated declarations visible to the Kotlin analysis session. Go to Definition
 * follows the original SQL expression while Go to Type Definition opens the projection.
 * The application-level provider only handles declarations marked by this project.
 */
internal class ProjectionNavigation(private val project: Project) :
    KotlinContentScopeRefiner, DirectNavigationProvider, Disposable {
    private val pending = mutableSetOf<KaModule>()
    private val views = mutableMapOf<String, Path>()
    private var directory: Path? = null

    override fun getEnlargementScopes(module: KaModule): List<GlobalSearchScope> =
        listOf(KaFirResolveExtensionGeneratedFilesScope(listOf(module)))

    /** A completion copy sees the same module as the source file from which it was copied. */
    fun attach(origin: PsiElement, declaration: KtClass, expressions: Map<Name, PsiElement>) {
        var module = KotlinProjectStructureProvider.getModule(project, origin, null)
        while (module is KaDanglingFileModule) module = module.contextModule
        val file = requireNotNull(declaration.containingKtFile.virtualFile)
        file.resolveExtensionFileModule = module
        declaration.putUserData(projectionClass, true)
        for (property in declaration.getProperties()) {
            property.putUserData(fieldExpression, expressions[property.nameAsName])
        }
        if (!KaResolutionScope.forModule(module).contains(file)) refresh(module)
    }

    /** The first query may have been resolved before this module included generated sources. */
    private fun refresh(module: KaModule) {
        if (!synchronized(pending) { pending.add(module) }) return
        val app = ApplicationManager.getApplication()
        app.invokeLater {
            synchronized(pending) { pending.remove(module) }
            if (!project.isDisposed) app.runWriteAction(Runnable {
                module.publishModuleStateModificationEvent(KotlinModuleStateModificationKind.UPDATE)
            })
        }
    }

    override fun getNavigationElement(element: PsiElement): PsiElement? {
        if (element.project !== project) return null
        element.getUserData(fieldExpression)?.let { return it.takeIf { source -> source.isValid } }
        if (element !is KtClass || element.getUserData(projectionClass) != true) return null
        return try {
            val path = materialize(element.containingKtFile)
            val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return null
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
    private fun materialize(file: KtFile): Path = views.getOrPut(file.text) {
        val root = directory ?: Files.createTempDirectory("kronos-projections-").also { directory = it }
        val path = Files.createTempFile(root, "view-", "-${file.name}")
        Files.write(path, file.text.toByteArray())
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
