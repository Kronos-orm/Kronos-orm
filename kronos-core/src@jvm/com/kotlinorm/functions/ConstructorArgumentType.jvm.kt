/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.functions

import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * The generated mapper inlines the concrete class and nullability at each read.
 * Bind common key, count and text descriptors once. The class literals allow
 * the JVM to fold the comparison without a Kotlin reflection lookup per cell.
 * A value class, a generic or any other logical target retains its full type.
 */
@PublishedApi
internal actual inline fun <reified T> constructorArgumentType(): KType {
    val target: Class<*> = T::class.java
    return when (target) {
        ConstructorTypes.boxedInt, Int::class.java ->
            if (null is T) ConstructorTypes.nullableInt else ConstructorTypes.int
        String::class.java ->
            if (null is T) ConstructorTypes.nullableString else ConstructorTypes.string
        ConstructorTypes.boxedLong, Long::class.java ->
            if (null is T) ConstructorTypes.nullableLong else ConstructorTypes.long
        else -> typeOf<T>()
    }
}

/** Existing inlined JVM calls reference these getters. Share their descriptors with concrete FIR reads. */
@PublishedApi
internal object ConstructorTypes {
    val boxedInt: Class<*> = Int::class.javaObjectType
    val boxedLong: Class<*> = Long::class.javaObjectType
    val int = SqlValueTypes.int
    val nullableInt = SqlValueTypes.nullableInt
    val string = SqlValueTypes.string
    val nullableString = SqlValueTypes.nullableString
    val long = SqlValueTypes.long
    val nullableLong = SqlValueTypes.nullableLong
}
