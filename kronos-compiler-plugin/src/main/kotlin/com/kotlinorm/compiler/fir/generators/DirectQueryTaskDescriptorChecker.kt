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

@file:OptIn(SymbolInternals::class)

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.ide.hasProjectionNavigationHost
import com.kotlinorm.compiler.fir.utils.argumentValue
import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.KronosAtomicQueryTaskClassId
import com.kotlinorm.compiler.utils.isTypedResultCall
import com.kotlinorm.compiler.utils.mayBeTypedResultCall
import com.kotlinorm.compiler.utils.resolveQueryTarget
import com.kotlinorm.compiler.utils.targetTypeInfoParameter
import com.kotlinorm.compiler.utils.targetTypeParameter
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.buildResolvedArgumentList
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.FirTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.typeContext
import org.jetbrains.kotlin.fir.types.withNullability

/**
 * Named-function refinement never receives constructors. At the end of call resolution,
 * KronosAtomicQueryTask(targetType = typeOf<User>(), sql = "...") has a parameter mapping
 * that distinguishes omitted metadata from an explicit null, regardless of argument order.
 */
internal object DirectQueryTaskDescriptorChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val constructor = expression.callable() as? FirConstructorSymbol ?: return
        // Use the constructed type so aliases work and same-named local classes stay untouched.
        val target = constructor.resolvedReturnType.fullyExpandedType()
        if (target.classId != KronosAtomicQueryTaskClassId) return
        expression.attachResultDescriptor(context.session, constructor)
    }
}

/** Exclude mapper overloads and user functions even when they share the query terminal name. */
internal fun FirNamedFunctionSymbol.acceptsResultDescriptor(): Boolean =
    name.mayBeTypedResultCall() && callableId.asSingleFqName().isTypedResultCall() &&
        fir.valueParameters.any { it.name == targetTypeInfoParameter }

/**
 * Supply omitted metadata for a direct task or a typed terminal such as query.firstOrNull<User>().
 * Resolve the parameter by name so named arguments keep their evaluation order and
 * a caller-supplied descriptor, including an explicit null, always wins.
 */
internal fun FirFunctionCall.attachResultDescriptor(session: FirSession, function: FirFunctionSymbol<*>) {
    val resolved = argumentList as? FirResolvedArgumentList ?: return
    if (resolved.mapping.values.any { it.name == targetTypeInfoParameter }) return
    if (hasProjectionNavigationHost(source)) return
    val parameter = function.fir.valueParameters.singleOrNull { it.name == targetTypeInfoParameter } ?: return
    val explicit = resolved.mapping.entries.firstOrNull { it.value.name == targetTypeParameter }
    // Match the actual typeOf symbol. A user function returning KType remains a dynamic target.
    val target: ConeKotlinType = resolveQueryTarget(
        terminal = (function as? FirNamedFunctionSymbol)?.name,
        explicit = explicit?.key,
        typeOfTarget = { argument ->
            argument.staticTypeOfArgument() ?: return
        },
        resultArgument = { name -> concreteArgument(function.typeParameterSymbols.indexOfFirst { it.name == name }) },
        nullable = { it.withNullability(true, session.typeContext) },
    ) ?: return
    // Keep the source argument list available to checkers and replace only the resolved mapping.
    val descriptor = staticTypeInfo(session, target) ?: return
    val mapping = LinkedHashMap(resolved.mapping)
    mapping[descriptor] = parameter
    replaceArgumentList(buildResolvedArgumentList(resolved.originalArgumentList ?: resolved, mapping))
}

/** Only the standard typeOf<T>() call carries a type we can safely describe at compile time. */
private fun FirExpression.staticTypeOfArgument(): ConeKotlinType? {
    val call = argumentValue() as? FirFunctionCall ?: return null
    if (call.callable()?.callableId != KotlinStdlib.typeOf) return null
    return call.concreteArgument(0)
}

/** An absent or unresolved type argument cannot provide a static descriptor. */
private fun FirFunctionCall.concreteArgument(index: Int): ConeKotlinType? {
    val argument = typeArguments.getOrNull(index) as? FirTypeProjectionWithVariance ?: return null
    return (argument.typeRef as? FirResolvedTypeRef)?.coneType
}
