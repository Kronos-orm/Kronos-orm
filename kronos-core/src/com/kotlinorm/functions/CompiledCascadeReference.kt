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

package com.kotlinorm.functions

import com.kotlinorm.beans.dsl.KTableForReference
import com.kotlinorm.cache.kPojoFieldMapCache
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf

/** For a class-qualified relation declared on a different model in the same cascade. */
inline fun <reified Owner : KPojo> compiledCascadeReference(scope: KTableForReference<*>, name: String): Any? {
    val type = typeOf<Owner>()
    val field = checkNotNull(kPojoFieldMapCache[type]?.get(name)) { "Missing cascade field $type.$name" }
    scope.addField(field.copy())
    return null
}
