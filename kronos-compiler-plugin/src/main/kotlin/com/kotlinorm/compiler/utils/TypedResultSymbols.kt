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
import org.jetbrains.kotlin.name.Name

/**
 * FIR enum visibility checks, descriptor generation and platform registration must agree on the terminal.
 * A member inherited from KSelectable may resolve to its declaring class or a fake override.
 * Cursor and total pages only expose toList. Mapper overloads share these names, so the
 * generator checks for an unfilled targetTypeInfo parameter before inserting a descriptor.
 */
private val typedResultCalls = buildSet {
    for (owner in listOf(
        FilteredQueryFqName, KSelectableFqName, SelectClauseFqName, JoinedSelectQueryFqName, UnionClauseFqName, FilteredRowsFqName,
        OffsetPageQueryFqName, KronosQueryTaskFqName, SqlExecutorFqName,
    )) {
        for (name in SelectQueryFunctionNames) add(owner.child(Name.identifier(name)))
    }
    for (owner in listOf(TotalPageQueryClassId.asSingleFqName(), CursorPageQueryFqName)) {
        add(owner.child(Name.identifier(ToListFunctionName)))
    }
    for (name in SqlExecutorQueryFunctionNames) {
        add(SqlExecutorFqName.child(Name.identifier(name)))
    }
}

private val typedResultNames = typedResultCalls.mapTo(mutableSetOf()) { it.shortName() }

/** Avoid building a qualified name for every unrelated call in an IR module. */
internal fun Name.mayBeTypedResultCall(): Boolean = this in typedResultNames

internal fun FqName.isTypedResultCall(): Boolean = this in typedResultCalls

/** An omitted KType argument on these terminals defaults to typeOf<T?>(). */
internal fun Name.defaultsToNullableResult(): Boolean =
    asString() == FirstOrNullFunctionName || asString() == QueryOneOrNullFunctionName

/** Parameter identities shared by generated query calls and platform registration. */
internal val targetTypeParameter = Name.identifier("targetType")
internal val targetTypeInfoParameter = Name.identifier("targetTypeInfo")
internal val resultTypeParameter = Name.identifier("T")

/**
 * Choose the result type once for both descriptor generation and provider registration.
 * An explicit KType wins even when it is dynamic, so queryList<Any>(targetType = runtimeType())
 * must not register Any. Only a named terminal can default to its reified parameter.
 *
 * The platform provider binds the same choice to an IrType owned by the output module.
 * Keep both lookups lazy to avoid resolving the unused branch of a generic call.
 */
internal inline fun <Argument : Any, Type : Any> resolveQueryTarget(
    terminal: Name?,
    explicit: Argument?,
    typeOfTarget: (Argument) -> Type?,
    resultArgument: (Name) -> Type?,
    nullable: (Type) -> Type,
): Type? {
    if (explicit != null) return typeOfTarget(explicit)
    if (terminal == null) return null
    val result = resultArgument(resultTypeParameter) ?: return null
    return if (terminal.defaultsToNullableResult()) nullable(result) else result
}
