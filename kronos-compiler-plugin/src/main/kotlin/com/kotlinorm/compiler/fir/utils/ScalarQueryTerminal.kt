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

import com.kotlinorm.compiler.utils.FindFunctionName
import com.kotlinorm.compiler.utils.FirstFunctionName
import com.kotlinorm.compiler.utils.FirstOrNullFunctionName
import com.kotlinorm.compiler.utils.SelectPackageFqName
import com.kotlinorm.compiler.utils.SelectTakeFunctionName
import com.kotlinorm.compiler.utils.SelectableQueryClassIds
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.name.CallableId

/** Shared by return-type refinement, diagnostics and projection rewriting. */
internal enum class ScalarQueryTerminal { FIRST, FIRST_OR_NULL, FIND }

/**
 * Classify the resolved declaration before interpreting its name. For example,
 * users.find { ... } can be a Kotlin collection call or the Kronos extension.
 * Only bare query members have scalar semantics. A wrapper or KronosRow mapper
 * belongs to an execution overload even when the mapper is a stored reference.
 */
internal fun CallableId.scalarQueryTerminal(argumentCount: Int): ScalarQueryTerminal? {
    val name = callableName.asString()
    // find is a top-level extension. first and firstOrNull are inherited query members.
    if (classId == null && packageName == SelectPackageFqName && name == FindFunctionName && argumentCount == 1) {
        return ScalarQueryTerminal.FIND
    }
    if (argumentCount != 0 || classId !in SelectableQueryClassIds) return null
    return when (name) {
        FirstFunctionName -> ScalarQueryTerminal.FIRST
        FirstOrNullFunctionName -> ScalarQueryTerminal.FIRST_OR_NULL
        else -> null
    }
}

/** Use the same argument count after resolution as during call refinement. */
internal fun FirFunctionCall.scalarQueryTerminal(): ScalarQueryTerminal? =
    callable()?.callableId?.scalarQueryTerminal(argumentList.arguments.size)

/** A user extension named take can return its receiver without imposing a SQL row bound. */
internal fun CallableId.isQueryTake(): Boolean =
    callableName == SelectTakeFunctionName &&
        (classId in SelectableQueryClassIds || (classId == null && packageName == SelectPackageFqName))
