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

package com.kotlinorm.compiler.fir.dsl.function

import com.kotlinorm.compiler.fir.utils.callable
import com.kotlinorm.compiler.utils.FunctionKind
import com.kotlinorm.compiler.utils.SqlCallChain
import com.kotlinorm.compiler.utils.SqlModifier
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.ClassId

/** Diagnostics and lowering must classify the same resolved overload. Unresolved candidates
 * are left to Kotlin, including calls whose spelling matches a Kronos modifier.
 */
internal val FirFunctionCall.functionSymbol: FirNamedFunctionSymbol?
    get() = callable() as? FirNamedFunctionSymbol

@OptIn(SymbolInternals::class)
internal fun FirNamedFunctionSymbol.extensionReceiverClassId(): ClassId? {
    val ref = fir.receiverParameter?.typeRef as? FirResolvedTypeRef ?: return null
    return (ref.coneType as? ConeClassLikeType)?.lookupTag?.classId
}

/** Both diagnostics and lowering classify a function by the same extension receiver. */
internal fun FirNamedFunctionSymbol.sqlFunctionKind() =
    FunctionKind.resolve(extensionReceiverClassId()?.asSingleFqName())

internal fun FirFunctionCall.sqlFunctionKind() = functionSymbol?.sqlFunctionKind() ?: FunctionKind.OTHER

internal fun FirFunctionCall.sqlCallChain() =
    SqlCallChain(this, { it.sqlModifier() }, { it.explicitReceiver as? FirFunctionCall })

internal fun FirFunctionCall.isSqlAggregate() = when (sqlCallChain().base.sqlFunctionKind()) {
    FunctionKind.OTHER, FunctionKind.SCALAR, FunctionKind.WINDOW -> false
    else -> true
}

internal fun FirFunctionCall.sqlModifier(): SqlModifier? {
    val id = functionSymbol?.callableId ?: return null
    return SqlModifier.resolve(id.classId?.asSingleFqName(), id.callableName.asString())
}

internal fun FirFunctionCall.isSqlOver() = sqlModifier() == SqlModifier.OVER
