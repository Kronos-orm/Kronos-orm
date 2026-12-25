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

package com.kotlinorm.compiler.fir.utils

import com.kotlinorm.compiler.utils.DslReceiverClassIds
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.KronosCollectionFactories
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.references.FirNamedReferenceWithCandidateBase
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.util.OperatorNameConventions

internal fun CallableId.isKotlinCollectionFactory() = this in KotlinStdlib.collectionFactories

/** A Unit result only describes a selector when it comes from the DSL's bracket operator. */
internal fun FirExpression.isDslBracketSelector() =
    this is FirFunctionCall && callable()?.callableId?.let {
        it.callableName == OperatorNameConventions.GET && it.classId in DslReceiverClassIds
    } == true

/**
 * Return the immediate arguments of a known collection constructor. The selected
 * DSL scopes may additionally supply a bracket operator. Callers decide when to
 * expand nested collections, so an INSERT value can retain a collection as one
 * bound argument. Kotlin indexing and user functions with matching names are
 * preserved as ordinary expressions.
 */
internal fun FirExpression.resolvedCollectionArguments(
    bracketScopes: Set<ClassId>,
    includeKronosFactories: Boolean = false
): List<FirExpression>? {
    return when (this) {
        is FirCollectionLiteral -> argumentList.arguments
        is FirVarargArgumentsExpression -> arguments
        is FirFunctionCall -> {
            val id = callable()?.callableId ?: return null
            // A bracket-shaped call only supplies fields inside a matching DSL scope.
            argumentList.arguments.takeIf { id.introducesCollection(bracketScopes, includeKronosFactories) }
        }
        else -> null
    }
}

/** Only a bracket operator owned by the current DSL can introduce a collection of fields. */
private fun CallableId.introducesCollection(scopes: Set<ClassId>, includeKronosFactories: Boolean): Boolean =
    isKotlinCollectionFactory() || (includeKronosFactories && this in KronosCollectionFactories) ||
        (callableName == OperatorNameConventions.GET && classId in scopes)

private val projectionFactoryNames = (KotlinStdlib.collectionFactories + KronosCollectionFactories)
    .mapTo(mutableSetOf()) { it.callableName }

/**
 * Projection return types are requested while Kotlin may still be inferring the lambda.
 * A call such as listOf(it.id, it.name) can have a candidate or only a source name at
 * this point. Inspect that syntax only for the provisional field list. Actual SQL
 * rewriting always uses resolvedCollectionArguments and the final declaration ID.
 */
internal fun FirExpression.projectionArguments(): List<FirExpression>? {
    if (this !is FirFunctionCall || calleeReference is FirResolvedNamedReference) {
        return resolvedCollectionArguments(DslReceiverClassIds, includeKronosFactories = true)
    }

    // A known overload takes precedence over its spelling, including user-defined factories.
    val candidate = (calleeReference as? FirNamedReferenceWithCandidateBase)?.candidateSymbol as? FirCallableSymbol<*>
    val id = candidate?.callableId
    val factory = when {
        id != null -> id.introducesCollection(DslReceiverClassIds, includeKronosFactories = true)
        calleeReference.name == OperatorNameConventions.GET -> explicitReceiver == null
        else -> calleeReference.name in projectionFactoryNames
    }
    return argumentList.arguments.takeIf { factory }
}
