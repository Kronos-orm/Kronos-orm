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
