/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.functions

import com.kotlinorm.interfaces.KronosRow
import kotlin.reflect.KType

/**
 * Read one constructor argument by its one-based SQL position. The compiler supplies
 * the expression's full Kotlin type so the wrapper can apply its declared storage,
 * custom codecs and nullability checks before the constructor runs.
 */
inline fun <reified T> compiledConstructorValue(row: KronosRow, position: Int): T =
    row.get(position, constructorArgumentType<T>()) as T

/** Supply the same logical type across a cursor without retaining any query or row. */
@PublishedApi
internal expect inline fun <reified T> constructorArgumentType(): KType

/**
 * FIR can emit a concrete read for an exact scalar, for example
 * `Summary(compiledConstructorInt(row, 1), compiledConstructorNullableString(row, 2))`.
 * The logical type and JVM return type are fixed before the cursor opens.
 * Each read still crosses KronosRow.get so wrapper-specific conversions apply.
 */
fun compiledConstructorInt(row: KronosRow, position: Int): Int =
    row.get(position, SqlValueTypes.int) as Int

/** A missing row on the optional side of a join can yield a null key. */
fun compiledConstructorNullableInt(row: KronosRow, position: Int): Int? =
    row.get(position, SqlValueTypes.nullableInt) as Int?

/** Preserve the full width of BIGINT keys and aggregate counts. */
fun compiledConstructorLong(row: KronosRow, position: Int): Long =
    row.get(position, SqlValueTypes.long) as Long

/** Let a nullable BIGINT remain null, including a null aggregate. */
fun compiledConstructorNullableLong(row: KronosRow, position: Int): Long? =
    row.get(position, SqlValueTypes.nullableLong) as Long?

/** Require a non-null string after storage and codec conversion. */
fun compiledConstructorString(row: KronosRow, position: Int): String =
    row.get(position, SqlValueTypes.string) as String

/** Preserve the distinction between a null value and the empty string. */
fun compiledConstructorNullableString(row: KronosRow, position: Int): String? =
    row.get(position, SqlValueTypes.nullableString) as String?
