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
import com.kotlinorm.compiler.fir.projection.KronosProjectionRegistry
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
import org.jetbrains.kotlin.toKtPsiSourceElement
import java.lang.ref.WeakReference

/** Share the class PSI between independent class and member requests, without retaining FIR after an edit. */
private class ProjectionView(val model: WeakReference<KronosProjectionModel>, val declaration: WeakReference<KtClass>)
private val resultView = Key.create<ProjectionView>("kronos.result")
private val contextView = Key.create<ProjectionView>("kronos.context")

/**
 * FIR builds the class before resolving some expressions such as rowNumber().over { ... }.
 * Resolve the visible fields again on navigation so the file reflects the same refinement
 * as property hover. A retained PSI node must never keep the compiler session alive.
 */
internal class ProjectionSource(session: FirSession, private val owner: ClassId, model: KronosProjectionModel) {
    private val sessionRef = WeakReference(session)
    private val symbol = WeakReference(model.symbol)
    val initialText = model.declarationText(owner)

    fun currentText(): String {
        val session = sessionRef.get() ?: return initialText
        val current = KronosProjectionRegistry.find(session, owner) ?: return initialText
        return if (current.symbol === symbol.get()) current.declarationText(owner) else initialText
    }
}

/** Present only public constructor properties. Hidden columns used for hydration stay internal. */
private fun KronosProjectionModel.declarationText(owner: ClassId): String = buildString {
    appendLine("package ${owner.packageFqName.asString()}.navigation")
    appendLine()
    appendLine("class ${nameFor(owner).asString()}(")
    for (field in fieldsFor(owner)) {
        append("    var `${field.name.asString()}`: ")
        ConeTypeRendererForReadability(this, idRendererCreator = ::ConeFullyQualifiedIdRenderer).render(field.type)
        appendLine(",")
    }
    appendLine(")")
}

/**
 * For select { [it.id.alias("uid")] }, hover needs a named Kotlin property. Its definition
 * still belongs to the alias expression. Keep the two targets separate and attach only
 * the generated class to the module, never a second physical source root.
 */
private fun KronosProjectionModel.declaration(session: FirSession, owner: ClassId): KtClass? {
    val origin = (anchor as? KtPsiSourceElement)?.psi ?: return null
    if (!origin.isValid || origin.project.isDisposed) return null
    val key = if (owner == contextClassId) contextView else resultView
    origin.getUserData(key)?.takeIf { it.model.get() === this }?.declaration?.get()?.let { return it }

    val properties = fieldsFor(owner)
    val name = nameFor(owner).asString()
    val source = ProjectionSource(session, owner, this)
    val origins = properties.associate { it.name to ((it.source as? KtPsiSourceElement)?.psi ?: origin) }
    val declaration = projectionNavigation(origin.project).view(origin, "$name.kt", source, origins) ?: return null
    origin.putUserData(key, ProjectionView(WeakReference(this), WeakReference(declaration)))
    return declaration
}

/** A real class PSI is required by the server's Go to Type Definition action. */
internal fun KronosProjectionModel.generatedClassSource(session: FirSession, ownerClassId: ClassId): KtSourceElement? =
    declaration(session, ownerClassId)?.toKtPsiSourceElement()
        ?: sourceDeclaration.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(ownerClassId))

/** Members can be requested before the owning FIR class symbol is bound. */
internal class ProjectionMemberSources(
    val constructorSource: KtSourceElement?,
    val fields: Map<Name, KtSourceElement?>
)

/** Resolve hover against the property declaration, even when an alias has no source property of its own. */
internal fun KronosProjectionModel.generatedMemberSources(
    session: FirSession,
    ownerClassId: ClassId
): ProjectionMemberSources {
    val view = declaration(session, ownerClassId)
    val members = view?.primaryConstructorParameters.orEmpty().associateBy { it.nameAsName }
    return ProjectionMemberSources(
        view?.toKtPsiSourceElement() ?: anchor,
        fieldsFor(ownerClassId).associate { field ->
            field.name to (members[field.name]?.toKtPsiSourceElement() ?: field.source ?: anchor)
        }
    )
}
