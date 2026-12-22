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

package com.kotlinorm.compiler.fir.projection

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.FirSessionComponent
import org.jetbrains.kotlin.fir.SessionConfiguration
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds generated projection models shared across FIR callbacks during one compilation.
 */
object KronosProjectionRegistry {
    private val FirSession.projectionState by FirSession.nullableSessionComponentAccessor<KronosProjectionSessionState>()

    /**
     * Registers a projection model produced while refining a select call.
     */
    fun register(session: FirSession, model: KronosProjectionModel) {
        val models = requireNotNull(session.projectionState).models
        models[model.classId] = model
        models[model.contextClassId] = model
        prepareMembers(session, model)
    }

    /**
     * Compiled row mapping needs every column, including those never read in Kotlin.
     * In the editor, let the FIR member scope request declarations after alias resolution.
     * Creating them at registration would publish placeholder types such as Any? for
     * rowNumber().over { ... }.alias("rn") before the receiver is resolved to Int?.
     */
    private fun prepareMembers(session: FirSession, model: KronosProjectionModel) {
        if (session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return
        KronosProjectionDeclarationGenerationExtension.projectionMembers(session, model.symbol, model)
        KronosProjectionDeclarationGenerationExtension.projectionMembers(session, model.contextSymbol, model)
    }

    /** Read an already prepared declaration in its owning session, without triggering generation. */
    internal fun generatedMembers(session: FirSession, classId: ClassId): KronosProjectionGeneratedMembers? {
        val state = session.projectionState ?: return null
        val model = state.models[classId] ?: return null
        val symbol = if (model.classId == classId) model.symbol else model.contextSymbol
        return state.members[symbol]
    }

    /**
     * Refines fields that were first seen as receiver-less alias literals before
     * FIR resolved the aliased scalar query call.
     */
    fun refineAliasFieldType(
        session: FirSession,
        alias: String,
        occurrence: ProjectionAliasOccurrence,
        type: ConeKotlinType
    ) {
        val state = session.projectionState ?: return
        val models = state.models
        val aliasName = Name.identifier(alias)
        // Each model has two keys. Visit the result key only, without allocating a
        // second copy of the session registry for each resolved alias.
        val updated = models.entries.mapNotNull { (id, model) ->
            if (id != model.classId) return@mapNotNull null
            val fields = model.fields.refineAlias(aliasName, occurrence, type)
            val contextFields = model.contextFields.refineAlias(aliasName, occurrence, type)
            if (fields === model.fields && contextFields === model.contextFields) {
                null
            } else {
                model.copy(fields = fields, contextFields = contextFields)
            }
        }
        // Replace both views together. Cached members still reference the old field types.
        updated.forEach { model ->
            models[model.classId] = model
            models[model.contextClassId] = model
            state.members.remove(model.symbol)
            state.members.remove(model.contextSymbol)
            prepareMembers(session, model)
        }
    }

    /**
     * Looks up a projection model by its generated class id.
     */
    fun find(session: FirSession, classId: ClassId): KronosProjectionModel? =
        session.projectionState?.models?.get(classId)

    /**
     * Returns all generated top-level projection class ids known to this compilation.
     */
    fun allTopLevelClassIds(session: FirSession): Set<ClassId> =
        session.projectionState?.models?.keys?.toSet().orEmpty()

    /**
     * Stores the FIR declaration generator registered for the current session.
     */
    @OptIn(SessionConfiguration::class)
    fun registerDeclarationGenerator(session: FirSession, generator: FirDeclarationGenerationExtension) {
        val state = session.projectionState ?: KronosProjectionSessionState().also {
            session.register(KronosProjectionSessionState::class, it)
        }
        state.generator = generator
    }

    /**
     * Returns the FIR declaration generator registered for the current session.
     */
    fun declarationGenerator(session: FirSession): FirDeclarationGenerationExtension? =
        session.projectionState?.generator

    internal fun memberCache(session: FirSession): ConcurrentHashMap<FirRegularClassSymbol, KronosProjectionGeneratedMembers> =
        requireNotNull(session.projectionState).members
}

/** The session owns all FIR graphs; the registry must not keep retired sessions alive. */
private class KronosProjectionSessionState : FirSessionComponent {
    val models = ConcurrentHashMap<ClassId, KronosProjectionModel>()
    val members = ConcurrentHashMap<FirRegularClassSymbol, KronosProjectionGeneratedMembers>()
    var generator: FirDeclarationGenerationExtension? = null
}

/**
 * Apply a resolved expression type to the field emitted by this alias occurrence.
 * An alias can be reused and nested source ranges can overlap. Select the smallest
 * matching range to avoid refining a surrounding expression with the same alias.
 * Keep unchanged entries and the original list when refinement has no effect.
 */
private fun List<KronosProjectionField>.refineAlias(
    alias: Name,
    occurrence: ProjectionAliasOccurrence,
    type: ConeKotlinType
): List<KronosProjectionField> {
    // Most models belong to a different lambda. Reject those without allocating
    // candidate lists, and preserve all ties for the innermost matching range.
    fun KronosProjectionField.matchSize(): Int? =
        aliasOccurrence?.takeIf { requestedName == alias && it.overlaps(occurrence) }?.rangeSize

    val narrowest = minOfOrNull { it.matchSize() ?: Int.MAX_VALUE } ?: return this
    if (narrowest == Int.MAX_VALUE) return this

    var changed = false
    val refined = map { field ->
        if (field.matchSize() == narrowest && field.type != type) {
            changed = true
            // Preserve the original symbol already bound to the call while updating member types.
            field.copy(type = type, signature = "${field.signature}:refined:${type}")
        } else {
            field
        }
    }
    return if (changed) refined else this
}
