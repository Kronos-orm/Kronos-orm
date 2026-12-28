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

import com.kotlinorm.compiler.fir.projection.KronosProjectionModel
import com.kotlinorm.compiler.fir.projection.fieldsFor
import com.kotlinorm.compiler.fir.projection.nameFor
import com.intellij.openapi.util.Key
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.renderer.ConeFullyQualifiedIdRenderer
import org.jetbrains.kotlin.fir.renderer.ConeTypeRendererForReadability
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.toKtPsiSourceElement
import java.lang.ref.WeakReference

/** Share the class PSI between independent class and member requests, without retaining FIR after an edit. */
private class ProjectionView(val model: WeakReference<KronosProjectionModel>, val declaration: WeakReference<KtClass>)
private val resultView = Key.create<ProjectionView>("kronos.result")
private val contextView = Key.create<ProjectionView>("kronos.context")

/**
 * For select { [it.id.alias("uid")] }, hover needs a named Kotlin property. Its definition
 * still belongs to the alias expression. Keep the two targets separate and attach only
 * the generated class to the module, never a second physical source root.
 */
private fun KronosProjectionModel.declaration(owner: ClassId): KtClass? {
    val origin = (anchor as? KtPsiSourceElement)?.psi ?: return null
    if (!origin.isValid || origin.project.isDisposed) return null
    val key = if (owner == contextClassId) contextView else resultView
    origin.getUserData(key)?.takeIf { it.model.get() === this }?.declaration?.get()?.let { return it }

    val properties = fieldsFor(owner)
    val name = nameFor(owner).asString()
    val text = buildString {
        appendLine("package ${owner.packageFqName.asString()}.navigation")
        appendLine()
        appendLine("class $name {")
        for (field in properties) {
            append("    val `${field.name.asString()}`: ")
            ConeTypeRendererForReadability(this, idRendererCreator = ::ConeFullyQualifiedIdRenderer).render(field.type)
            appendLine(" get() = error(\"Generated projection\")")
        }
        appendLine("}")
    }
    val file = KtPsiFactory.contextual(origin).createPhysicalFile("$name.kt", text)
    val declaration = file.declarations.single() as KtClass
    val origins = properties.associate { it.name to ((it.source as? KtPsiSourceElement)?.psi ?: origin) }
    if (!projectionNavigation(origin.project).attach(origin, declaration, origins)) return null
    origin.putUserData(key, ProjectionView(WeakReference(this), WeakReference(declaration)))
    return declaration
}

/** A real class PSI is required by the server's Go to Type Definition action. */
@Suppress("UNUSED_PARAMETER")
internal fun KronosProjectionModel.generatedClassSource(session: FirSession, ownerClassId: ClassId): KtSourceElement? =
    declaration(ownerClassId)?.toKtPsiSourceElement()
        ?: sourceDeclaration.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(ownerClassId))

/** Members can be requested before the owning FIR class symbol is bound. */
internal class ProjectionMemberSources(
    val constructorSource: KtSourceElement?,
    val fields: Map<Name, KtSourceElement?>
)

/** Resolve hover against the property declaration, even when an alias has no source property of its own. */
@Suppress("UNUSED_PARAMETER")
internal fun KronosProjectionModel.generatedMemberSources(
    session: FirSession,
    ownerClassId: ClassId
): ProjectionMemberSources {
    val view = declaration(ownerClassId)
    val members = view?.getProperties().orEmpty().associateBy { it.nameAsName }
    return ProjectionMemberSources(
        view?.toKtPsiSourceElement() ?: anchor,
        fieldsFor(ownerClassId).associate { field ->
            field.name to (members[field.name]?.toKtPsiSourceElement() ?: field.source ?: anchor)
        }
    )
}
