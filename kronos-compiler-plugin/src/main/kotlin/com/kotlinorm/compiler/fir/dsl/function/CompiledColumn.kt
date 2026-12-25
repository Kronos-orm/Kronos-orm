/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.compiler.fir.dsl.function

import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.utils.CompiledHelper
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression

/** The row and Kotlin property name passed by compiledColumn(row, "age"). */
internal class CompiledColumn(val owner: FirExpression, val name: String)

/** A resolved helper can be used by the field predicate even when its name is dynamic. */
internal fun FirExpression.columnHelper(): FirFunctionCall? {
    val call = this as? FirFunctionCall ?: return null
    return call.takeIf { it.callable()?.callableId?.asSingleFqName() == CompiledHelper.COLUMN.fqName }
}

/** Flatten a helper only when its name is a direct string literal and its owner remains available. */
internal fun FirFunctionCall.columnArguments(): CompiledColumn? {
    val arguments = argumentList.arguments
    val owner = arguments.firstOrNull() ?: return null
    val name = (arguments.getOrNull(1) as? FirLiteralExpression)?.value as? String ?: return null
    return CompiledColumn(owner, name)
}
