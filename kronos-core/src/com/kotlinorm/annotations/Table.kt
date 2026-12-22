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
 * Maps an entity and sets the default convention for all its implicit column names.
 * For example, `@Table("people", naming = NamingStrategy.LINE_HUMP)` keeps the
 * table name and maps a property named userId to user_id. [Column] can override it.
 * Without a convention the table and columns use their respective global settings.
 *
 * @property name A nonempty database name always takes precedence.
 * @property naming Built-in convention evaluated by the compiler.
 * @property namingWith Kotlin object implementing [KronosNamingStrategy], used instead of [naming].
 * The interface itself denotes an unspecified object.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Table(
    val name: String = "",
    val naming: NamingStrategy = NamingStrategy.INHERIT,
    val namingWith: KClass<out KronosNamingStrategy> = KronosNamingStrategy::class,
)
