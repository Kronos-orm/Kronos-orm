/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.utils

/**
 * Entry point for generated scalar reads such as a count's first<Long>(). The compiler
 * verifies the complete parent list, including any Serializable edge, before emitting a
 * call. The same library may serve code compiled against common and JVM declarations.
 * Never cache caller-supplied types, values, field metadata or codec decisions here.
 */
fun generatedScalarTypeInfo(key: String, nullable: Boolean, serializable: Boolean): StaticTypeInfo {
    val descriptor = when (key) {
        "kotlin.Byte" -> byteDescriptor
        "kotlin.Short" -> shortDescriptor
        "kotlin.Int" -> intDescriptor
        "kotlin.Long" -> longDescriptor
        "kotlin.Float" -> floatDescriptor
        "kotlin.Double" -> doubleDescriptor
        else -> nonNumericDescriptor(key)
    }
    return descriptor.read(nullable, serializable)
}

/** Non-numeric primitives and text have no Number supertype. Reject unknown compiler keys. */
private fun nonNumericDescriptor(key: String): ScalarDescriptor = when (key) {
    "kotlin.Boolean" -> booleanDescriptor
    "kotlin.Char" -> charDescriptor
    "kotlin.String" -> stringDescriptor
    else -> error("Unsupported generated scalar type: $key")
}

/**
 * Keep both root nullabilities without changing the invariant Comparable<Self> argument.
 * Every non-empty list, including nested arguments, uses the same read-only snapshot as
 * generated entity metadata. Java List.set must never alter a subsequent query's type.
 */
private class ScalarDescriptor(key: String) {
    private val type = StaticTypeRef(key, false)
    private val comparable = StaticTypeRef(
        "kotlin.Comparable", false, generatedTypeList(StaticTypeArgument(StaticTypeVariance.INVARIANT, type))
    )
    private val common = StaticTypeInfo(type, when (key) {
        "kotlin.String" -> generatedTypeList(comparable, StaticTypeRef("kotlin.CharSequence", false))
        "kotlin.Char", "kotlin.Boolean" -> generatedTypeList(comparable)
        else -> generatedTypeList(StaticTypeRef("kotlin.Number", false), comparable)
    })
    private val jvm = common.copy(
        directSupertypes = generatedTypeList(*common.directSupertypes.toTypedArray(), StaticTypeRef("java.io.Serializable", false))
    )
    private val optional = common.copy(type = type.copy(nullable = true))
    private val optionalJvm = jvm.copy(type = optional.type)

    fun read(nullable: Boolean, serializable: Boolean): StaticTypeInfo = when {
        serializable -> if (nullable) optionalJvm else jvm
        nullable -> optional
        else -> common
    }
}

private val byteDescriptor = ScalarDescriptor("kotlin.Byte")
private val shortDescriptor = ScalarDescriptor("kotlin.Short")
private val intDescriptor = ScalarDescriptor("kotlin.Int")
private val longDescriptor = ScalarDescriptor("kotlin.Long")
private val floatDescriptor = ScalarDescriptor("kotlin.Float")
private val doubleDescriptor = ScalarDescriptor("kotlin.Double")
private val booleanDescriptor = ScalarDescriptor("kotlin.Boolean")
private val charDescriptor = ScalarDescriptor("kotlin.Char")
private val stringDescriptor = ScalarDescriptor("kotlin.String")
