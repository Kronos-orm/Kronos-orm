/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.annotations

import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KronosNamingStrategy
import kotlin.reflect.KClass

/**
 * Fix the naming convention of one entity at compile time, for example
 * `@Naming(NamingStrategy.LINE_HUMP)`. Explicit [Table] and [Column] names win.
 * Without either naming annotation the two global strategies remain configurable.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class Naming(val strategy: NamingStrategy)

/**
 * Use a Kotlin object implementing [KronosNamingStrategy] for this entity's implicit
 * table and column names. The generated initializer calls the object directly.
 * Use [Naming] instead for a built-in convention. Applying both is an error.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class NamingWith(val strategy: KClass<out KronosNamingStrategy>)
