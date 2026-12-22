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

import com.kotlinorm.compiler.fir.utils.argumentValue
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.MappingAnnotations
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.extractEnumValueArgumentInfo
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.toAnnotationClassIdSafe
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirGetClassCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.name.Name

/** Inherit delegates a column to its entity and a table to the corresponding Kronos default. */
internal sealed interface EntityNaming {
    data object Inherit : EntityNaming
    data class BuiltIn(val strategy: Name) : EntityNaming
    data class Custom(val strategy: FirRegularClassSymbol) : EntityNaming
}

/** Preserve the source of the enum entry for diagnostics on named and positional arguments. */
internal fun FirAnnotation.builtInNamingArgument(): FirExpression? =
    findArgumentByName(EntityNamingSymbols.naming)?.argumentValue()

/** An unresolved or foreign enum must never be mistaken for a built-in naming convention. */
internal fun FirAnnotation.builtInNamingEntry(): Name? {
    val entry = builtInNamingArgument()?.extractEnumValueArgumentInfo() ?: return null
    if (entry.enumClassId != EntityNamingSymbols.builtIn) return null
    return when (val name = entry.enumEntryName) {
        EntityNamingSymbols.inherit, EntityNamingSymbols.none, EntityNamingSymbols.lineHump -> name
        else -> null
    }
}

/** Point diagnostics at the class literal even for a named argument. */
internal fun FirAnnotation.namingStrategyArgument(): FirExpression? =
    findArgumentByName(EntityNamingSymbols.namingWith)?.argumentValue()

/** Expand type aliases before testing object identity. The checker also needs non-object symbols. */
@OptIn(UnresolvedExpressionTypeAccess::class)
internal fun FirAnnotation.namingStrategyClass(session: FirSession): FirRegularClassSymbol? {
    val literal = namingStrategyArgument() as? FirGetClassCall ?: return null
    // The IDE can visit a class literal before its KClass<T> type is available.
    val argument = literal.coneTypeOrNull?.typeArguments?.singleOrNull() as? ConeKotlinTypeProjection ?: return null
    return argument.type.fullyExpandedType(session).toClassSymbol(session) as? FirRegularClassSymbol
}

/**
 * Missing and explicitly empty names both request convention-based naming. A null
 * result instead means a supplied expression cannot yet be evaluated. Wait for
 * positional arguments to acquire names before deciding anything was omitted.
 */
internal fun FirAnnotation.mappingName(session: FirSession): String? {
    if (!hasResolvedArgumentMapping()) return null
    if (findArgumentByName(MappingAnnotations.name) == null) return ""
    return constantString(session, MappingAnnotations.name)
}

/**
 * Resolve the concrete table's policy independently from its literal name. For
 * example, @Table("users", naming = NONE) still controls inherited userId columns.
 */
internal fun FirClass.resolveEntityNaming(session: FirSession): EntityNaming? {
    if (annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
    val table = getAnnotationByClassId(EntityNamingSymbols.table, session) ?: return EntityNaming.Inherit
    return table.resolveNaming(session)
}

/**
 * Both @Table and @Column use the same pair of optional strategies. Treat explicit
 * INHERIT and KronosNamingStrategy::class exactly like omitted arguments, while
 * unresolved symbols and conflicting strategies must defer generation.
 */
internal fun FirAnnotation.resolveNaming(session: FirSession): EntityNaming? {
    if (!hasResolvedArgumentMapping()) return null
    val builtIn = resolveBuiltInNaming() ?: return null
    if (namingStrategyArgument() == null) return builtIn

    // The interface itself is the default sentinel, never a dispatch receiver.
    val symbol = namingStrategyClass(session) ?: return null
    if (symbol.classId == EntityNamingSymbols.contract) return builtIn
    if (symbol.classKind != ClassKind.OBJECT || builtIn != EntityNaming.Inherit) return null
    return EntityNaming.Custom(symbol)
}

/** Keep a missing enum argument distinct from one whose owner or entry is unresolved. */
private fun FirAnnotation.resolveBuiltInNaming(): EntityNaming? {
    if (builtInNamingArgument() == null) return EntityNaming.Inherit
    val entry = builtInNamingEntry() ?: return null
    return if (entry == EntityNamingSymbols.inherit) EntityNaming.Inherit else EntityNaming.BuiltIn(entry)
}
