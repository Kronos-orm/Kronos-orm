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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.utils.registerGenerator
import com.kotlinorm.compiler.fir.generators.ProjectionDeclarationBuilder
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirImplementationDetail
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

/**
 * Input: the projection or context ClassId requested by FIR.
 * Output: a session-owned class symbol and the visible properties of its cached declaration.
 * Early binding during select refinement and later top-level lookup share the same symbol.
 */
@OptIn(FirImplementationDetail::class, ExperimentalTopLevelDeclarationsGenerationApi::class)
class KronosProjectionDeclarationGenerationExtension(
    session: FirSession
) : FirDeclarationGenerationExtension(session) {
    init {
        KronosProjectionRegistry.registerDeclarationGenerator(session, this)
    }

    /**
     * Projection classes are created on demand from the call-refinement registry.
     */
    override fun getTopLevelClassIds(): Set<ClassId> =
        KronosProjectionRegistry.allTopLevelClassIds(session)

    /**
     * Makes the generated projection package visible to top-level class lookup and backend output.
     */
    override fun hasPackage(packageFqName: FqName): Boolean =
        packageFqName == GeneratedProjectionPackageFqName || super.hasPackage(packageFqName)

    /**
     * Resolves a generated top-level projection class from registry state.
     */
    override fun generateTopLevelClassLikeDeclaration(classId: ClassId): FirClassLikeSymbol<*>? {
        val model = KronosProjectionRegistry.find(session, classId) ?: return null
        return bindClass(session, model, classId, this)
    }

    /**
     * Exposes generated projection field names to FIR member scope lookup.
     */
    override fun getCallableNamesForClass(
        classSymbol: FirClassSymbol<*>,
        context: MemberGenerationContext
    ): Set<Name> {
        val model = KronosProjectionRegistry.find(session, classSymbol.classId) ?: return emptySet()
        return model.fieldsFor(classSymbol.classId).mapTo(mutableSetOf(SpecialNames.INIT)) { it.name }
    }

    /**
     * Generates projection field symbols when FIR asks for members of the synthetic class.
     */
    override fun generateProperties(
        callableId: CallableId,
        context: MemberGenerationContext?
    ): List<FirPropertySymbol> {
        val classSymbol = context?.owner as? FirRegularClassSymbol ?: return emptyList()
        val model = KronosProjectionRegistry.find(session, classSymbol.classId) ?: return emptyList()
        val members = projectionMembers(session, classSymbol, model)
        // Hydration keys have backing storage, but the member scope must not expose them.
        return listOfNotNull(members.visibleProperty(callableId.callableName)?.symbol)
    }

    /**
     * Exposes the primary constructor of the generated data class to FIR scopes.
     */
    override fun generateConstructors(context: MemberGenerationContext): List<FirConstructorSymbol> {
        val classSymbol = context.owner as? FirRegularClassSymbol ?: return emptyList()
        val model = KronosProjectionRegistry.find(session, classSymbol.classId) ?: return emptyList()
        return listOf(projectionMembers(session, classSymbol, model).constructor.symbol)
    }

    companion object {
        fun ensureProjectionClassBound(session: FirSession, model: KronosProjectionModel) {
            bindClass(session, model, model.classId)
        }

        fun ensureContextClassBound(session: FirSession, model: KronosProjectionModel) {
            bindClass(session, model, model.contextClassId)
        }

        /**
         * Bind the model's stable symbol to its FIR class once. Associate the declaration with the
         * active generator before binding so later member resolution can find its generated
         * constructor and properties.
         */
        private fun bindClass(
            session: FirSession,
            model: KronosProjectionModel,
            classId: ClassId,
            generator: FirDeclarationGenerationExtension? = null,
        ): FirRegularClassSymbol {
            val symbol = model.symbolFor(classId)
            if (symbol.isBound) return symbol
            val owner = generator ?: KronosProjectionRegistry.declarationGenerator(session)
                ?: error("Kronos projection declaration generator is not registered for this FIR session")
            val declaration = ProjectionDeclarationBuilder.buildProjectionClass(session, symbol, model, classId)
            declaration.registerGenerator(owner)
            symbol.bind(declaration)
            return symbol
        }

        /** A single cache entry owns both constructor parameters and their linked properties. */
        fun projectionMembers(
            session: FirSession,
            classSymbol: FirRegularClassSymbol,
            model: KronosProjectionModel
        ): KronosProjectionGeneratedMembers = KronosProjectionRegistry.memberCache(session).computeIfAbsent(classSymbol) {
            ProjectionDeclarationBuilder.buildMembers(session, classSymbol, model)
        }
    }
}

data class KronosProjectionGeneratedMembers(
    val constructor: FirConstructor,
    val storage: List<ProjectionStorageProperty>,
    val sourceId: ClassId?,
    val tableId: ClassId?,
    val queryFile: FirFileSymbol,
) {
    internal val storageByName = storage.associateBy { it.property.name }
    val properties = storage.mapNotNull { it.visibleProperty }

    /** Resolve a public projection member by its output name without scanning every selected property. */
    internal fun visibleProperty(name: Name): FirProperty? =
        storageByName[name]?.visibleProperty
}

data class ProjectionStorageProperty(
    val property: FirProperty,
    /** Original property for a direct alias whose local classifier has no global IR symbol. */
    val sourceName: Name?,
    /** Only a base table's context can refer to columns outside the output labels. */
    val sourceColumn: Boolean = false,
) {
    /** The same visibility gate applies to enumeration and individual member resolution. */
    internal val visibleProperty: FirProperty?
        get() = property.takeIf { it.status.visibility == Visibilities.Public }
}

/**
 * Marks FIR declarations synthesized for generated select projection classes.
 */
object KronosProjectionGeneratedDeclarationKey : GeneratedDeclarationKey()

internal fun KronosProjectionModel.fieldsFor(classId: ClassId): List<KronosProjectionField> =
    if (classId == contextClassId) contextFields else fields

internal fun KronosProjectionModel.nameFor(classId: ClassId): Name =
    if (classId == contextClassId) contextName else name

private fun KronosProjectionModel.symbolFor(classId: ClassId): FirRegularClassSymbol =
    if (classId == contextClassId) contextSymbol else symbol
