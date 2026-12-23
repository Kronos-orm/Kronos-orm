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

@file:OptIn(SymbolInternals::class, UnresolvedExpressionTypeAccess::class, DirectDeclarationsAccess::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.EntityNaming
import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.KronosObjectClassId
import com.kotlinorm.compiler.utils.NamingStrategyMembers
import com.kotlinorm.compiler.utils.fixedDatabaseName
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildArgumentList
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildResolvedQualifier
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.name.Name

/**
 * Read the runtime Kronos singleton rather than capturing configuration at compile time.
 * For example, __logicDelete must see the strategy installed before a model is created.
 * Resolve the getter and its dispatch receiver together for both naming and field policies.
 */
internal fun kronosPropertyAccess(session: FirSession, propertyName: Name): FirExpression? {
    val kronos = session.symbolProvider.getClassLikeSymbolByClassId(KronosObjectClassId) as? FirRegularClassSymbol
        ?: return null
    return objectQualifier(kronos).configurationProperty(kronos, propertyName)
}

/** Use the declaring class to resolve each part of a path such as Kronos.naming.column. */
private fun FirExpression.configurationProperty(owner: FirRegularClassSymbol, propertyName: Name): FirExpression? {
    val strategy = owner.fir.declarations.filterIsInstance<FirProperty>().singleOrNull {
        it.name == propertyName
    } ?: return null
    // Read the configurable strategy on the entity instance initialization path.
    val receiver = this
    return buildPropertyAccessExpression {
        coneTypeOrNull = strategy.symbol.resolvedReturnType
        explicitReceiver = receiver
        dispatchReceiver = receiver
        calleeReference = buildResolvedNamedReference {
            name = strategy.name
            resolvedSymbol = strategy.symbol
        }
    }
}

/** Keep explicit table names verbatim across the entity, its columns and its strategies. */
internal fun ResolvedEntity.tableNameExpression(): FirExpression? {
    val resolved = table ?: return null
    return resolved.name?.let(::stringLiteral)
        ?: namingExpression(NamingStrategyMembers.table, owner.classId.shortClassName.asString())
}

/**
 * Fold known conventions to literals and emit a direct call for a custom singleton.
 * An inherited column convention uses the concrete table policy. If the table also
 * inherits, read the corresponding global setting at initialization.
 * Always create a new FIR receiver and argument for each generated field.
 */
internal fun ResolvedEntity.namingExpression(
    strategyName: Name,
    input: String,
    columnNaming: EntityNaming = EntityNaming.Inherit,
): FirExpression? {
    val policy = if (columnNaming == EntityNaming.Inherit) naming else columnNaming
    val receiver = when (val rule = policy) {
        null -> return null
        is EntityNaming.BuiltIn -> return stringLiteral(fixedDatabaseName(rule.strategy, input))
        is EntityNaming.Custom -> objectQualifier(rule.strategy)
        EntityNaming.Inherit -> {
            val config = session.symbolProvider.getClassLikeSymbolByClassId(EntityNamingSymbols.configuration)
                as? FirRegularClassSymbol ?: return null
            kronosPropertyAccess(session, EntityNamingSymbols.naming)?.configurationProperty(config, strategyName)
                ?: return null
        }
    }
    return receiver.convertDatabaseName(session, input)
}

/**
 * Bind the interface method rather than inspecting overloads declared on a custom
 * singleton. For example, `object Names : BaseNaming()` can inherit k2db(String)
 * and also declare an unrelated k2db(Int). Dispatch the former on Names directly.
 */
private fun FirExpression.convertDatabaseName(session: FirSession, input: String): FirExpression? {
    val strategyAccess = this
    val namingClass = session.symbolProvider.getClassLikeSymbolByClassId(EntityNamingSymbols.contract)
        as? FirRegularClassSymbol ?: return null
    val function = namingClass.fir.declarations.filterIsInstance<FirNamedFunction>().singleOrNull {
        it.name == NamingStrategyMembers.toDatabase && it.valueParameters.size == 1
    } ?: return null
    val argument = stringLiteral(input)
    return buildFunctionCall {
        coneTypeOrNull = function.symbol.resolvedReturnType
        explicitReceiver = strategyAccess
        dispatchReceiver = strategyAccess
        argumentList = buildResolvedArgumentList(
            buildArgumentList { arguments += argument },
            linkedMapOf(argument to function.valueParameters.single()),
        )
        calleeReference = buildResolvedNamedReference {
            name = function.name
            resolvedSymbol = function.symbol
        }
    }
}

/** Construct a receiver for an object such as Kronos or the IgnoreRules companion. */
internal fun objectQualifier(symbol: FirRegularClassSymbol): FirResolvedQualifier = buildResolvedQualifier {
    coneTypeOrNull = symbol.constructType(emptyArray(), false)
    packageFqName = symbol.classId.packageFqName
    relativeClassFqName = symbol.classId.relativeClassName
    qualifierSymbol = symbol
    accessedObjectSymbol = symbol
    resolvedToCompanionObject = false
}
