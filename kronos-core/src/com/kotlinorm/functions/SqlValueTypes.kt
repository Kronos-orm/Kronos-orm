/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.functions

import kotlin.reflect.typeOf

/**
 * Fixed logical types shared by generated binders and constructor readers.
 * A cursor can match these by identity, including a nullable outer-join key.
 * Only built-in types belong here, so the cache cannot retain application classes.
 */
@PublishedApi
internal object SqlValueTypes {
    val int = typeOf<Int>()
    val nullableInt = typeOf<Int?>()
    val long = typeOf<Long>()
    val nullableLong = typeOf<Long?>()
    val string = typeOf<String>()
    val nullableString = typeOf<String?>()
    val boolean = typeOf<Boolean>()
}
