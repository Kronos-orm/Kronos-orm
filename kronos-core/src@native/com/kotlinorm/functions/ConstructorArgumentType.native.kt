/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.functions

import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** Native keeps the original reified descriptor, including generics and nullability. */
@PublishedApi
internal actual inline fun <reified T> constructorArgumentType(): KType = typeOf<T>()
