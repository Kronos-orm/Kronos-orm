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

package com.kotlinorm.compiler.fir.projection

import com.kotlinorm.compiler.utils.HavingFunctionName
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.JoinedConstructorSelectClauseClassId
import com.kotlinorm.compiler.utils.JoinSelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.SelectFunctionName
import com.kotlinorm.compiler.utils.SelectGroupByFunctionName
import com.kotlinorm.compiler.utils.SelectSortingFunctionNames
import com.kotlinorm.compiler.utils.SelectExtensionId
import com.kotlinorm.compiler.utils.WhereFunctionName
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.util.OperatorNameConventions



/** Resolved Kotlin and Core symbols used across projection analysis and diagnostics. */
internal object ProjectionSymbols {
    // Both Core helpers declare the same three reified arguments, in the order below.
    val generatedHelpers = setOf(SelectGeneratedProjectionCallableId, JoinSelectGeneratedProjectionCallableId)
    val generatedHelperNames = generatedHelpers.mapTo(mutableSetOf()) { it.asSingleFqName() }
    const val sourceIndex = 0
    const val resultIndex = 1
    const val contextIndex = 2
    const val typeCount = 3

    val implicitRow = Name.identifier("it")
    val excludeColumns = OperatorNameConventions.MINUS
    val pairBuilder = KotlinStdlib.to

    // An extension receiver and its row parameter are the two inputs of a stored DSL lambda.
    val invokeRowCallback = CallableId(KotlinStdlib.binaryFunction, OperatorNameConventions.INVOKE)

    // These clauses see all joined sources after null extension. ON is evaluated earlier.
    val postJoinCallbacks = buildSet {
        for (owner in listOf(JoinedSelectQueryClassId, JoinedConstructorSelectClauseClassId)) {
            add(CallableId(owner, WhereFunctionName))
            add(CallableId(owner, HavingFunctionName))
            add(CallableId(owner, SelectGroupByFunctionName))
            SelectSortingFunctionNames.forEach { add(CallableId(owner, it)) }
        }
    }

    val bigDecimal = ClassId.topLevel(FqName("java.math.BigDecimal"))
    val bigInteger = ClassId.topLevel(FqName("java.math.BigInteger"))
}

/** Only Core select extensions and JoinSource.select create a projection. */
internal fun CallableId.isProjectionEntryPoint(): Boolean =
    this == SelectExtensionId || (callableName == SelectFunctionName && classId?.isJoinSourceClassId() == true)

/** Distinguish entity, database-qualified and derived select overloads sharing the same CallableId. */
@OptIn(SymbolInternals::class)
internal fun FirNamedFunctionSymbol.projectionReceiverId(): ClassId? =
    ((fir.receiverParameter?.typeRef as? FirResolvedTypeRef)?.coneType as? ConeClassLikeType)?.lookupTag?.classId
