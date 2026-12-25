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

import com.kotlinorm.compiler.utils.MappingAnnotations
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.toAnnotationClassIdSafe
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

/**
 * Resolve strategy precedence without inventing a fallback for unresolved annotation values.
 * Return null until the annotation identity or enable argument is known.
 */
internal fun ResolvedEntity.resolveEntityStrategy(annotationName: FqName): EntityStrategySelection? {
    val annotationId = ClassId.topLevel(annotationName)
    if (!(allowsStrategy(annotationId) ?: return null)) return EntityStrategySelection.Disabled

    // Local declarations precede all inherited fields. Once a local winner is
    // known, neither a later inferred property nor an unresolved parent can change it.
    for (property in localProperties) {
        if (property.annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
        val annotation = property.getAnnotationByClassId(annotationId, session) ?: continue
        return EntityStrategySelection.Property(
            property.asEntityProperty(owner) ?: return null, annotation.strategyEnabled(session) ?: return null
        )
    }

    return resolveInheritedStrategy(annotationId)
}

/** An omitted class policy allows a field strategy. An unresolved annotation cannot imply permission. */
private fun ResolvedEntity.allowsStrategy(annotationId: ClassId): Boolean? {
    if (declaration.annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
    val annotation = declaration.getAnnotationByClassId(annotationId, session) ?: return true
    return annotation.strategyEnabled(session)
}

/**
 * Consult the inherited fields only after checking local declarations. The
 * resolved list already applies override precedence and type substitution.
 * An unresolved parent can still supply the winning strategy, so only select
 * the global default after all inherited fields have been inspected.
 */
private fun ResolvedEntity.resolveInheritedStrategy(annotationId: ClassId): EntityStrategySelection? {
    for (field in properties ?: return null) {
        // Local declarations have already been considered without resolving any parents.
        if (field.owner == owner) continue
        val property = field.declaration
        if (property.annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
        val annotation = property.getAnnotationByClassId(annotationId, session) ?: continue
        return EntityStrategySelection.Property(field, annotation.strategyEnabled(session) ?: return null)
    }
    return EntityStrategySelection.Global
}

/** All four strategy annotations default to true only when enable was omitted. */
private fun FirAnnotation.strategyEnabled(session: FirSession): Boolean? =
    if (hasResolvedArgumentMapping() && argumentMapping.mapping.isEmpty()) true
    else constantBoolean(session, MappingAnnotations.enable)
