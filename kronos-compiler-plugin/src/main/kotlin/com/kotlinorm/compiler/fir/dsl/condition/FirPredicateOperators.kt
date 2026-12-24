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

package com.kotlinorm.compiler.fir.dsl.condition

import com.kotlinorm.compiler.fir.dsl.FirRuntimeCalls
import com.kotlinorm.compiler.fir.generators.objectQualifier
import com.kotlinorm.compiler.utils.CompiledHelper
import com.kotlinorm.compiler.utils.SyntaxExprPackageFqName
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

/** These are class IDs only. FIR symbols and expression nodes always belong to the current compilation. */
private val predicateOperators = mapOf(
    "EQ" to "Equal", "NOT_EQ" to "NotEqual",
    "LT" to "LessThan", "LT_EQ" to "LessThanEqual",
    "GT" to "GreaterThan", "GT_EQ" to "GreaterThanEqual",
    "AND" to "And", "OR" to "Or"
).mapValues { (_, name) -> ClassId(SyntaxExprPackageFqName, FqName("SqlBinaryOperator.$name"), isLocal = false) }

/** Emit the syntax singleton itself, e.g. `SqlBinaryOperator.GreaterThanEqual` for `it.age >= age`. */
internal fun FirRuntimeCalls.predicateOperator(kind: String): FirExpression? {
    val id = predicateOperators[kind] ?: return null
    val symbol = session.symbolProvider.getClassLikeSymbolByClassId(id) as? FirRegularClassSymbol ?: return null
    return objectQualifier(symbol)
}

/** Boolean children already carry their own bindings. A parent only needs the operator and nullable SQL nodes. */
internal fun FirRuntimeCalls.logicalPredicate(
    origin: FirExpression, site: String, kind: String, left: FirExpression, right: FirExpression
): FirExpression? {
    val operator = predicateOperator(kind) ?: return null
    return emit(origin, CompiledHelper.LOGICAL_PREDICATE, text(site), operator, left, right)
}
