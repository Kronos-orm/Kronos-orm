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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.utils

import java.util.Collections
import kotlin.reflect.KClassifier
import kotlin.reflect.KType
import kotlin.reflect.KTypeProjection

internal actual fun discoverGeneratedTypeProviders(): Iterable<GeneratedTypeProvider> = java.util.ServiceLoader.load(GeneratedTypeProvider::class.java)

internal actual fun initializePlatformGeneratedMetadata() { generatedTypeMetadata() }

/**
 * JVM platform registration has no side effects. A compiler literal is reusable only
 * with the runtime classifier implementation and a known immutable argument list.
 * A hand-built TypeReference can retain its caller's mutable, initially empty list.
 */
internal actual fun canReuseGeneratedRegistration(type: KType): Boolean {
    if (!type.isRuntimeType()) return false
    val arguments = type.arguments
    if (arguments !== Collections.emptyList<KTypeProjection>() && arguments !== emptyList<KTypeProjection>()) return false
    val runtimeClass: KClassifier = Any::class
    return type.classifier?.javaClass === runtimeClass.javaClass
}
