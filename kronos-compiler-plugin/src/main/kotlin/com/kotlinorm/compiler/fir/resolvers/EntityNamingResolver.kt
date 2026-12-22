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

/** Only a resolved class with no naming annotation may consult Kronos at runtime. */
internal sealed interface EntityNaming {
    data object Global : EntityNaming
    data class BuiltIn(val strategy: Name) : EntityNaming
    data class Custom(val strategy: FirRegularClassSymbol) : EntityNaming
}

/** Point diagnostics at the enum entry or class literal even for a named argument. */
internal fun FirAnnotation.namingStrategyArgument(): FirExpression? =
    findArgumentByName(EntityNamingSymbols.strategy)?.argumentValue()

/** Expand type aliases before testing object identity. The checker also needs non-object symbols. */
@OptIn(UnresolvedExpressionTypeAccess::class)
internal fun FirAnnotation.namingStrategyClass(session: FirSession): FirRegularClassSymbol? {
    val literal = namingStrategyArgument() as? FirGetClassCall ?: return null
    // The IDE can visit a class literal before its KClass<T> type is available.
    val argument = literal.coneTypeOrNull?.typeArguments?.singleOrNull() as? ConeKotlinTypeProjection ?: return null
    return argument.type.fullyExpandedType(session).toClassSymbol(session) as? FirRegularClassSymbol
}

/**
 * Resolve the strategy of the concrete entity once, including for inherited columns.
 * For example, a child annotated with `@Naming(NamingStrategy.NONE)` keeps its
 * parent's userId spelling unless the property declares its own column name.
 * An unresolved or invalid annotation defers generation and never selects Global.
 */
internal fun FirClass.resolveEntityNaming(session: FirSession): EntityNaming? {
    if (annotations.any { it.toAnnotationClassIdSafe(session) == null }) return null
    val builtIn = getAnnotationByClassId(EntityNamingSymbols.naming, session)
    val custom = getAnnotationByClassId(EntityNamingSymbols.namingWith, session)
    if (builtIn != null && custom != null) return null
    if (builtIn != null) return builtIn.builtInNaming()
    if (custom == null) return EntityNaming.Global

    // A class literal identifies a receiver only for a singleton. Never invent a constructor call.
    val symbol = custom.namingStrategyClass(session) ?: return null
    if (symbol.classKind != ClassKind.OBJECT) return null
    return EntityNaming.Custom(symbol)
}

/** Validate the enum owner as well as the entry before constant folding the name. */
private fun FirAnnotation.builtInNaming(): EntityNaming.BuiltIn? {
    val entry = namingStrategyArgument()?.extractEnumValueArgumentInfo() ?: return null
    if (entry.enumClassId != EntityNamingSymbols.builtIn) return null
    return when (val name = entry.enumEntryName) {
        EntityNamingSymbols.none, EntityNamingSymbols.lineHump -> EntityNaming.BuiltIn(name)
        else -> null
    }
}
