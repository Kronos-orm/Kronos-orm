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
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Kotlin uses a data class declaration as the origin of the synthesized equals and
 * component functions. Mark it as plugin-generated so the original entity class cannot
 * replace the generated projection symbol in the editor's type renderer.
 */
@Suppress("UNUSED_PARAMETER")
internal fun KronosProjectionModel.generatedClassSource(session: FirSession, ownerClassId: ClassId): KtSourceElement? =
    sourceDeclaration.fakeElement(KtFakeSourceElementKind.PluginGenerated.Custom(ownerClassId))

/** Members can be requested before the owning FIR class symbol is bound. */
internal class ProjectionMemberSources(
    val constructorSource: KtSourceElement?,
    val fields: Map<Name, KtSourceElement?>
)

/**
 * Keep each projected field attached to its declaring expression. For example,
 * row.uid in a consumer points to the alias in select { [it.id.alias("uid")] }.
 * Implicit fields without their own expression point at the projection itself.
 */
@Suppress("UNUSED_PARAMETER")
internal fun KronosProjectionModel.generatedMemberSources(
    session: FirSession,
    ownerClassId: ClassId
): ProjectionMemberSources = ProjectionMemberSources(
    anchor,
    fieldsFor(ownerClassId).associate { field -> field.name to (field.source ?: anchor) }
)
