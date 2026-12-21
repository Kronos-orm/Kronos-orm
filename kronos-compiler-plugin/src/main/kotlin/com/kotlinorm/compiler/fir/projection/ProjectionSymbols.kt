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
import com.kotlinorm.compiler.utils.JoinSelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.SelectGeneratedProjectionCallableId
import com.kotlinorm.compiler.utils.KotlinStdlib
import com.kotlinorm.compiler.utils.ProjectionFunctionNames
import com.kotlinorm.compiler.utils.SelectGroupByFunctionName
import com.kotlinorm.compiler.utils.SelectOrderByFunctionName
import com.kotlinorm.compiler.utils.SelectSortedByFunctionName
import com.kotlinorm.compiler.utils.SelectSortedByDescendingFunctionName
import com.kotlinorm.compiler.utils.SelectPackageFqName
import com.kotlinorm.compiler.utils.WhereFunctionName
import com.kotlinorm.compiler.utils.isJoinSourceClassId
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
    val postJoinCallbacks = setOf(
        CallableId(JoinedSelectQueryClassId, WhereFunctionName),
        CallableId(JoinedSelectQueryClassId, HavingFunctionName),
        CallableId(JoinedSelectQueryClassId, SelectGroupByFunctionName),
        CallableId(JoinedSelectQueryClassId, SelectOrderByFunctionName),
        CallableId(JoinedSelectQueryClassId, SelectSortedByFunctionName),
        CallableId(JoinedSelectQueryClassId, SelectSortedByDescendingFunctionName)
    )

    val bigDecimal = ClassId.topLevel(FqName("java.math.BigDecimal"))
    val bigInteger = ClassId.topLevel(FqName("java.math.BigInteger"))
}

/** Only Core top-level select/map extensions and JoinSource members create a new projection. */
internal fun CallableId.isProjectionEntryPoint(): Boolean =
    callableName in ProjectionFunctionNames && (
        (classId == null && packageName == SelectPackageFqName) || classId?.isJoinSourceClassId() == true
    )
