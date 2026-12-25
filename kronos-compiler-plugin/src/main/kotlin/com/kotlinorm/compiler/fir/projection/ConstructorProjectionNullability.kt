/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.fir.utils.argumentValue
import com.kotlinorm.compiler.fir.utils.directLambda
import com.kotlinorm.compiler.fir.utils.dslBody
import com.kotlinorm.compiler.fir.utils.joinRows
import com.kotlinorm.compiler.fir.utils.lastExpression
import com.kotlinorm.compiler.fir.utils.rowBindings
import com.kotlinorm.compiler.fir.utils.withoutCasts
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.resolve.substitution.substitutorByMap
import org.jetbrains.kotlin.fir.resolve.toClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.isSubtypeOf

/**
 * Kotlin sees a concrete right row in `leftJoin { ... }.select { Card(a.id, b.name) }`.
 * The database can return NULL for b.name even if the entity declares String. Revisit
 * the original selector after SQL lowering and report the actual incompatible argument.
 */
context(context: CheckerContext, reporter: DiagnosticReporter)
internal fun FirFunctionCall.checkJoinedConstructorArguments() {
    val selector = argumentList.arguments.firstOrNull()?.directLambda() ?: return
    if (selector.joinRows?.optional.isNullOrEmpty()) return
    val constructor = selector.dslBody?.lastExpression() as? FirFunctionCall ?: return
    val mapping = (constructor.argumentList as? FirResolvedArgumentList)?.mapping ?: return
    val rows = selector.rowBindings(isUpdate = false)
    val result = constructor.coneTypeOrNull as? ConeClassLikeType ?: return
    val owner = result.toClassSymbol(context.session) as? FirRegularClassSymbol ?: return
    // For Card<String?>, test the bound type instead of the declaration's bare T.
    val arguments = owner.typeParameterSymbols.zip(result.typeArguments).mapNotNull { (parameter, argument) ->
        (argument as? ConeKotlinTypeProjection)?.type?.let { parameter to it }
    }.toMap()
    val substitution = substitutorByMap(arguments, context.session)
    val sqlNull = context.session.builtinTypes.nullableNothingType.coneType
    for ((argument, parameter) in mapping) {
        val value = argument.argumentValue()
        // A coalesced value has its own result type. Only direct column reads inherit null extension.
        if (!rows.nullExtended(value.withoutCasts())) continue
        val type = (parameter.returnTypeRef as? FirResolvedTypeRef)?.coneType ?: continue
        if (!sqlNull.isSubtypeOf(substitution.substituteOrSelf(type), context.session)) {
            reporter.reportOn(value.source, KronosProjectionDiagnostics.OUTER_JOIN_REQUIRES_NULLABLE_ARGUMENT)
        }
    }
}
