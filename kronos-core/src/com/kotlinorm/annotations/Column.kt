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
 * Overrides the mapping of one property. For example, `@Column(naming = NamingStrategy.NONE)`
 * keeps userId unchanged even on an entity using snake case. Without an override,
 * the column inherits the entity convention from [Table] or the global field strategy.
 *
 * @property name A nonempty database name always takes precedence.
 * @property naming Built-in convention evaluated by the compiler.
 * @property namingWith Kotlin object implementing [KronosNamingStrategy], used instead of [naming].
 * The interface itself denotes an unspecified object.
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.RUNTIME)
annotation class Column(
    val name: String = "",
    val naming: NamingStrategy = NamingStrategy.INHERIT,
    val namingWith: KClass<out KronosNamingStrategy> = KronosNamingStrategy::class,
)
