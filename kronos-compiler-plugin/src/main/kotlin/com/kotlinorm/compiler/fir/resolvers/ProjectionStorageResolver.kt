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

package com.kotlinorm.compiler.fir.resolvers

import com.kotlinorm.compiler.fir.projection.KronosProjectionField
import com.kotlinorm.compiler.fir.projection.KronosProjectionRegistry
import com.kotlinorm.compiler.fir.utils.isKPojoLikeType
import com.kotlinorm.compiler.utils.CascadeAnnotationClassId
import com.kotlinorm.compiler.utils.MappingAnnotations
import com.kotlinorm.compiler.utils.SerializeAnnotationClassId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.processAllDeclarations
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Resolves storage metadata that must survive a change of projection name.
 *
 * ```kotlin
 * User().select { [it.settings.alias("preferences")] }
 * ```
 *
 * Resolved result
 *
 * ```text
 * preferences → source User.settings → serialized = true
 * ```
 *
 * This assumes settings has @Serialize. A derived query reads the preceding projection model before
 * generated fields have backend annotations.
 */
@OptIn(SymbolInternals::class)
internal class ProjectionStorageResolver(private val session: FirSession, source: ConeKotlinType) {
    private val root = source.toClassSymbol(session)
    private val properties = mutableMapOf<ClassId, Map<Name, FirProperty>>()

    private fun owner(field: KronosProjectionField): FirClassSymbol<*>? {
        val id = field.sourceClassId ?: return root.takeIf { field.isSourceAlias }
        if (id == root?.classId) return root
        if (id.isLocal) return null
        return session.symbolProvider.getClassLikeSymbolByClassId(id) as? FirClassSymbol<*>
    }

    /**
     * Carry serialization metadata from each source field to its projected field. Read generated
     * sources from the session's projection model because their backend annotations may be absent.
     * For a declared entity, inspect the original property for the serialization annotation.
     */
    fun storage(fields: List<KronosProjectionField>): List<KronosProjectionField> = fields.map { field ->
        val ownerId = field.sourceClassId ?: root?.classId?.takeIf { field.isSourceAlias }
            ?: return@map field
        val model = KronosProjectionRegistry.find(session, ownerId)
        val serialized = if (model != null) {
            model.storageFields(ownerId).any { it.name == field.sourceName && it.serialized }
        } else {
            owner(field)?.let { members(it)[field.sourceName]?.hasAnnotation(SerializeAnnotationClassId, session) } == true
        }
        if (serialized) field.copy(serialized = true) else field
    }

    /** Keep the local keys needed to hydrate selected relations, including keys declared on the reverse side. */
    fun cascadeKeys(fields: List<KronosProjectionField>): Map<Name, List<KronosProjectionField>> {
        val keys = mutableMapOf<Name, List<KronosProjectionField>>()
        for (field in fields) {
            val owner = owner(field) ?: continue
            val sourceMembers = members(owner)
            val relation = sourceMembers[field.sourceName] ?: continue
            val local = relation.keys(MappingAnnotations.cascadeProperties).toMutableSet()
            val target = relation.target()
            if (target != null) {
                // A reverse cascade names this row’s keys on its target side.
                for (reverse in members(target).values) {
                    if (reverse.keys(MappingAnnotations.cascadeProperties).isNotEmpty() && reverse.target()?.classId == owner.classId) {
                        local.addAll(reverse.keys(MappingAnnotations.cascadeTargetProperties))
                    }
                }
            }
            if (local.isEmpty()) continue
            keys[field.name] = local.mapNotNull { name ->
                val key = sourceMembers[name] ?: return@mapNotNull null
                val type = (key.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return@mapNotNull null
                KronosProjectionField(name, type, key.source, sourceClassId = owner.classId,
                    serialized = key.hasAnnotation(SerializeAnnotationClassId, session),
                    signature = "cascadeLocal:${relation.name}:$name", isSourceAlias = true)
            }
        }
        return keys
    }

    private fun members(owner: FirClassSymbol<*>): Map<Name, FirProperty> =
        properties.getOrPut(owner.classId) {
            val result = linkedMapOf<Name, FirProperty>()
            owner.processAllDeclarations(session, FirResolvePhase.STATUS) { symbol ->
                if (symbol is FirPropertySymbol) result[symbol.name] = symbol.fir
            }
            result
        }

    private fun FirProperty.target(): FirClassSymbol<*>? {
        val type = (returnTypeRef as? FirResolvedTypeRef)?.coneType ?: return null
        val element = (type.typeArguments.firstOrNull() as? ConeKotlinTypeProjection)?.type ?: type
        if (!element.isKPojoLikeType(session)) return null
        return element.toClassSymbol(session)
    }

    private fun FirProperty.keys(parameter: Name): List<Name> =
        getAnnotationByClassId(CascadeAnnotationClassId, session)
            ?.findArgumentByName(parameter)?.names().orEmpty()

    private fun FirExpression.names(): List<Name> = when (this) {
        is FirWrappedArgumentExpression -> expression.names()
        is FirCollectionLiteral -> argumentList.arguments.flatMap { it.names() }
        is FirVarargArgumentsExpression -> arguments.flatMap { it.names() }
        is FirLiteralExpression -> listOfNotNull((value as? String)?.let(Name::identifier))
        else -> emptyList()
    }
}
