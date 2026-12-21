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

/** In count(id).filter { ... }.over { ... }, only DSL-owned calls modify the aggregate. */
internal enum class SqlModifier(val method: String) {
    ORDER(SelectOrderByFunctionName.asString()),
    WITHIN(WithinGroupFunctionName),
    FILTER(FilterModifierFunctionName),
    OVER(OverFunctionName);

    companion object {
        private val names = entries.associateBy { it.method } +
            (SelectSortedByFunctionName.asString() to ORDER) +
            (SelectSortedByDescendingFunctionName.asString() to ORDER)
        fun resolve(owner: FqName?, method: String): SqlModifier? =
            when (owner) {
                KTableForSelectFqName, KTableForSortFqName -> names[method]
                else -> null
            }
    }
}


/** Capabilities follow the declared extension receiver, including user-defined functions. */
internal enum class FunctionKind(
    scope: String?,
    val allowed: Set<SqlModifier> = emptySet(),
    val required: SqlModifier? = null
) {
    SCALAR("SqlScalarScope"),
    AGGREGATE("SqlAggregateScope", setOf(SqlModifier.FILTER, SqlModifier.OVER)),
    ORDERED("SqlOrderedAggregateScope", setOf(SqlModifier.ORDER, SqlModifier.FILTER)),
    ORDERED_SET("SqlOrderedSetScope", setOf(SqlModifier.WITHIN, SqlModifier.FILTER), SqlModifier.WITHIN),
    WINDOW("SqlWindowScope", setOf(SqlModifier.OVER), SqlModifier.OVER),
    OTHER(null);

    private val fqName = scope?.let { FqName("com.kotlinorm.functions.$it") }

    companion object {
        private val byReceiver = entries.mapNotNull { kind -> kind.fqName?.let { it to kind } }.toMap()
        fun resolve(receiver: FqName?): FunctionKind = byReceiver[receiver] ?: OTHER
    }
}

/** Both FIR and IR read the outside-in chain up to the first non-DSL call. */
internal class SqlCallChain<C : Any>(call: C, modifier: (C) -> SqlModifier?, receiver: (C) -> C?) {
    val parts = linkedMapOf<SqlModifier, C>()
    var duplicate: C? = null
    val base: C
    init {
        var current = call
        while (true) {
            val kind = modifier(current) ?: break
            if (parts.put(kind, current) != null) duplicate = current
            current = receiver(current) ?: break
        }
        base = current
    }
}
