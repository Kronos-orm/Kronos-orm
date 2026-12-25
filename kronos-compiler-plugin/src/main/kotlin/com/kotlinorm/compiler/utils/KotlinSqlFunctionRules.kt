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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.FqName

internal enum class KotlinSqlFunctionReceiverKind {
    Extension,
    Dispatch
}

internal enum class KotlinSqlFunctionKind {
    Direct,
    SubstringFrom,
    SubstringRange
}

/**
 * Maps an exact Kotlin callable to the SQL function used when a DSL-specific lowering allows it.
 */
internal data class KotlinSqlFunctionRule(
    val callableFqName: FqName,
    val sqlFunctionName: String,
    val receiverFqName: FqName,
    val receiverKind: KotlinSqlFunctionReceiverKind = KotlinSqlFunctionReceiverKind.Extension,
    val valueParameterCount: Int = 0,
    val sqlValueArgumentCount: Int = valueParameterCount,
    val kind: KotlinSqlFunctionKind = KotlinSqlFunctionKind.Direct,
    val propertyGetter: Boolean = false,
    val requiresFalseTrailingArgument: Boolean = false
)

private val CharSequenceFqName = FqName("kotlin.CharSequence")

internal val KotlinSqlFunctionRules = listOf(
    KotlinSqlFunctionRule(FqName("kotlin.text.uppercase"), "upper", StringFqName),
    KotlinSqlFunctionRule(FqName("kotlin.text.lowercase"), "lower", StringFqName),
    KotlinSqlFunctionRule(
        callableFqName = FqName("kotlin.String.length"),
        sqlFunctionName = "length",
        receiverFqName = StringFqName,
        receiverKind = KotlinSqlFunctionReceiverKind.Dispatch,
        propertyGetter = true
    ),
    KotlinSqlFunctionRule(FqName("kotlin.text.count"), "length", CharSequenceFqName),
    KotlinSqlFunctionRule(
        callableFqName = FqName("kotlin.text.replace"),
        sqlFunctionName = "replace",
        receiverFqName = StringFqName,
        valueParameterCount = 3,
        sqlValueArgumentCount = 2,
        requiresFalseTrailingArgument = true
    ),
    KotlinSqlFunctionRule(
        callableFqName = FqName("kotlin.text.substring"),
        sqlFunctionName = "substr",
        receiverFqName = StringFqName,
        valueParameterCount = 1,
        kind = KotlinSqlFunctionKind.SubstringFrom
    ),
    KotlinSqlFunctionRule(
        callableFqName = FqName("kotlin.text.substring"),
        sqlFunctionName = "substr",
        receiverFqName = StringFqName,
        valueParameterCount = 2,
        kind = KotlinSqlFunctionKind.SubstringRange
    ),
    KotlinSqlFunctionRule(
        callableFqName = FqName("kotlin.String.subSequence"),
        sqlFunctionName = "substr",
        receiverFqName = StringFqName,
        receiverKind = KotlinSqlFunctionReceiverKind.Dispatch,
        valueParameterCount = 2,
        kind = KotlinSqlFunctionKind.SubstringRange
    ),
    KotlinSqlFunctionRule(FqName("kotlin.text.take"), "left", StringFqName, valueParameterCount = 1),
    KotlinSqlFunctionRule(FqName("kotlin.text.takeLast"), "right", StringFqName, valueParameterCount = 1)
)
