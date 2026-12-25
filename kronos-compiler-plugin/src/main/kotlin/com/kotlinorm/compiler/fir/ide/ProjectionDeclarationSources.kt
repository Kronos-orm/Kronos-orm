@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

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

import com.kotlinorm.compiler.fir.projection.KronosProjectionField
import com.kotlinorm.compiler.fir.projection.KronosProjectionModel
import com.kotlinorm.compiler.fir.projection.fieldsFor
import com.kotlinorm.compiler.fir.projection.nameFor
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtRealPsiSourceElement
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.renderer.ConeFullyQualifiedIdRenderer
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.fir.renderer.ConeTypeRendererForReadability
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtElement

/**
 * Give IDE navigation a readable projection declaration without adding a second source
 * declaration to the compiled package. CLI compilation only needs synthetic source anchors.
 */
private fun KronosProjectionModel.generatedDeclarationSource(): KtSourceElement? =
    sourceDeclaration.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(classId))

internal fun KronosProjectionModel.generatedClassSource(session: FirSession, ownerClassId: ClassId): KtSourceElement? =
    if (session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) {
        // Analysis sessions may have no project for a detached file. Never fabricate CLI sources there.
        generatedNavigationClass(ownerClassId)?.declarationSource()
    } else {
        generatedDeclarationSource()
    }

/** Supplies stock editor navigation and documentation with a readable generated declaration. */
private fun KronosProjectionModel.generatedNavigationClass(ownerClassId: ClassId): KtClass? {
    val fields = fieldsFor(ownerClassId)
    val original = anchor as? KtPsiSourceElement ?: return null
    if (!hasProjectionNavigationHost(anchor)) return null
    val text = buildString {
        appendLine("// IDE view of ${ownerClassId.asSingleFqName().asString()}; not a compiled source file.")
        appendLine("package ${ownerClassId.packageFqName.asString()}.navigation")
        appendLine("class ${nameFor(ownerClassId).asString()} {")
        fields.forEach { field ->
            val owner = field.sourceClassId?.asFqNameString()
            if (owner != null) {
                val origin = "$owner.${field.sourceName.asString()}".replace("*/", "* /").replace("/*", "/ *")
                appendLine("    /** Source: `$origin` */")
            }
            appendLine("    var `${field.name.asString()}`: ${field.type.declarationTypeText()}")
            appendLine("        get() = error(\"Compiler-generated projection\")")
            appendLine("        set(value) {}")
        }
        appendLine("}")
    }
    val file = original.generatedNavigationFile(
        "${nameFor(ownerClassId).asString()}.kt", text, ownerClassId == contextClassId,
        ownerClassId.asSingleFqName().asString()
    )
    return file.declarations.single() as KtClass
}

/** Members can be requested before the owning FIR class symbol is bound. */
internal class ProjectionMemberSources(
    val constructorSource: KtSourceElement?,
    val fields: Map<Name, KtSourceElement?>
)

/**
 * Share one source per visible field between the constructor parameter and its property.
 * The compiler needs distinct synthetic anchors for diagnostics. In the editor each
 * field points at its readable declaration, if the project can provide navigation.
 */
internal fun KronosProjectionModel.generatedMemberSources(
    session: FirSession,
    ownerClassId: ClassId
): ProjectionMemberSources {
    if (session.lazyDeclarationResolver === FirDummyCompilerLazyDeclarationResolver) {
        val fields = fieldsFor(ownerClassId).associate { field ->
            field.name to generatedMemberAnchor(field, ownerClassId)
        }
        return ProjectionMemberSources(generatedDeclarationSource(), fields)
    }

    // Obtain both targets from one PSI file without reading the unbound class symbol.
    val declaration = generatedNavigationClass(ownerClassId)
    val fields = declaration?.getProperties().orEmpty().associate { property ->
        property.nameAsName!! to property.declarationSource()
    }
    return ProjectionMemberSources(declaration?.declarationSource(), fields)
}

private fun KronosProjectionModel.generatedMemberAnchor(
    field: KronosProjectionField,
    ownerClassId: ClassId,
): KtSourceElement? =
    (field.source ?: anchor).fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(ownerClassId to field.name))

private fun ConeKotlinType.declarationTypeText(): String = StringBuilder().also { result ->
    ConeTypeRendererForReadability(result, idRendererCreator = ::ConeFullyQualifiedIdRenderer).render(this)
}.toString()

private fun KtElement.declarationSource(): KtSourceElement =
    KtRealPsiSourceElement::class.java.constructors.single { it.parameterCount == 1 }
        .newInstance(this) as KtSourceElement
