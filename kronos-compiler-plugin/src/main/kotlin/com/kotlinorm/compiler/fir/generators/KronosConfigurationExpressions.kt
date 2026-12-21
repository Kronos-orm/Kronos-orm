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

import com.kotlinorm.compiler.utils.KronosObjectClassId
import com.kotlinorm.compiler.utils.NamingStrategyMembers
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
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Read the runtime Kronos singleton rather than capturing configuration at compile time.
 * For example, __logicDelete must see the strategy installed before a model is created.
 * Resolve the getter and its dispatch receiver together for both naming and field policies.
 */
internal fun kronosPropertyAccess(session: FirSession, propertyName: Name): FirExpression? {
    val kronos = session.symbolProvider.getClassLikeSymbolByClassId(KronosObjectClassId) as? FirRegularClassSymbol
        ?: return null
    val strategy = kronos.fir.declarations.filterIsInstance<FirProperty>().singleOrNull {
        it.name == propertyName
    } ?: return null
    // Read the configurable strategy on the entity instance initialization path.
    val receiver = objectQualifier(kronos)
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

/** Use exactly the same table name for the entity, its columns and its strategy fields. */
internal fun tableNameExpression(session: FirSession, owner: ClassId, explicitName: String?): FirExpression? =
    explicitName?.let(::stringLiteral) ?: namingExpression(session, NamingStrategyMembers.table, owner.shortClassName.asString())

/**
 * Generate Kronos.fieldNamingStrategy.k2db("userId") or its table equivalent.
 * Bind k2db on the resolved strategy type so aliases of the strategy interface work.
 */
internal fun namingExpression(session: FirSession, strategyName: Name, input: String): FirExpression? {
    val strategyAccess = kronosPropertyAccess(session, strategyName) ?: return null
    val strategyType = strategyAccess.coneTypeOrNull?.fullyExpandedType(session) as? ConeClassLikeType
        ?: return null
    val namingClass = session.symbolProvider.getClassLikeSymbolByClassId(strategyType.lookupTag.classId)
        as? FirRegularClassSymbol ?: return null
    // Resolve the conversion method on the strategy, not the Kronos singleton.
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
