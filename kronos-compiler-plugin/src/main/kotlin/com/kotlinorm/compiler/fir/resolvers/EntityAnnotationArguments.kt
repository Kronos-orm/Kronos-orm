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
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.utils.KotlinStdlib
import org.jetbrains.kotlin.fir.FirEvaluatorResult
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.findArgumentByName
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirAnnotationCall
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirExpressionEvaluator
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.resolve.transformers.FirDummyCompilerLazyDeclarationResolver
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.lazyDeclarationResolver
import org.jetbrains.kotlin.name.Name

/** Positional arguments acquire names only after the annotation constructor is resolved. */
internal fun FirAnnotation.hasResolvedArgumentMapping(): Boolean =
    this !is FirAnnotationCall || argumentList.arguments.size == argumentMapping.mapping.size

/**
 * Follow an already bound const chain such as COLUMN -> DEFAULT_COLUMN -> "user_id".
 * Reading the declaration directly avoids requesting body resolution while a generated
 * member is being declared. Do not evaluate ordinary getters or guess the result of
 * a pending constant expression. A cyclic initializer is left to Kotlin diagnostics.
 */
@OptIn(SymbolInternals::class)
internal fun FirExpression.annotationConstant(): Any? {
    var value = argumentValue()
    if (value is FirLiteralExpression) return value.value

    // Allocate the cycle guard only for references, never for ordinary literals.
    val visited = mutableSetOf<FirPropertySymbol>()
    while (value is FirPropertyAccessExpression) {
        val property = value.callable() as? FirPropertySymbol ?: return null
        if (!visited.add(property) || !property.fir.status.isConst) return null
        value = property.fir.initializer?.argumentValue() ?: return null
    }
    return (value as? FirLiteralExpression)?.value
}

/**
 * Let Kotlin evaluate compound constants such as @Column(PREFIX + "id") and
 * @ColumnType(DECIMAL, 8 + 2). Use the annotation API so Kotlin handles
 * the declared argument type, overflow and errors. Do not start evaluation
 * from a partially resolved IDE class or use an error as a default value.
 */
private fun FirAnnotation.evaluatedArgument(session: FirSession, name: Name): FirExpression? {
    if (session.lazyDeclarationResolver !== FirDummyCompilerLazyDeclarationResolver) return null
    if (!hasResolvedArgumentMapping()) return null
    val value = FirExpressionEvaluator.evaluateAnnotationArguments(this, session)[name]
    return (value as? FirEvaluatorResult.Evaluated)?.result as? FirExpression
}

/** Read the common literal or already bound reference without evaluating a whole annotation. */
private fun FirAnnotation.constantArgument(session: FirSession, name: Name): Any? {
    val expression = findArgumentByName(name) ?: return null
    return expression.annotationConstant() ?: evaluatedArgument(session, name)?.annotationConstant()
}

/** A missing or not yet resolved argument has no value. Callers decide whether omission is legal. */
internal fun FirAnnotation.constantString(session: FirSession, name: Name) = constantArgument(session, name) as? String

/** Keep an explicit false distinct from an unresolved strategy flag. */
internal fun FirAnnotation.constantBoolean(session: FirSession, name: Name) = constantArgument(session, name) as? Boolean

/** Dimensions default to zero only when omitted from the annotation. */
internal fun FirAnnotation?.optionalDimension(session: FirSession, name: Name): Int? {
    if (this == null || findArgumentByName(name) == null) return 0
    return (constantArgument(session, name) as? Number)?.toInt()
}

/**
 * Read both ["id", NAME] and arrayOf("id", NAME). A resolved arrayOf may have
 * one synthetic vararg group. Preserve order and reject a partial index or cascade
 * whenever even one entry is unknown, including an unresolved spread.
 */
internal fun FirExpression.annotationArrayElements(): List<FirExpression>? {
    val argument = argumentValue()
    // Only the built-in array factory has annotation array semantics.
    val elements = when (argument) {
        is FirCollectionLiteral -> argument.argumentList.arguments
        is FirVarargArgumentsExpression -> argument.arguments
        is FirFunctionCall -> {
            if (argument.callable()?.callableId != KotlinStdlib.arrayOfFunction) return null
            argument.argumentList.arguments
        }
        else -> return null
    }
    val group = elements.singleOrNull() as? FirVarargArgumentsExpression
    return group?.arguments ?: elements
}

/** An unresolved column must not silently shorten a compound index or a cascade key. */
internal fun FirAnnotation.constantStrings(session: FirSession, name: Name): List<String>? {
    val argument = findArgumentByName(name) ?: return null
    return argument.stringElements() ?: evaluatedArgument(session, name)?.stringElements()
}

/** Read the entire array in source order, without mixing partially folded and unresolved values. */
private fun FirExpression.stringElements(): List<String>? {
    return annotationArrayElements()?.map { it.annotationConstant() as? String ?: return null }
}
