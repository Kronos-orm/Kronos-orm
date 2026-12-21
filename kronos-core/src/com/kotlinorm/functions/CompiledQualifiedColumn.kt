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

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.cache.kPojoFieldMapCache
import com.kotlinorm.interfaces.KPojo
import kotlin.reflect.typeOf

/** Resolve an unbound reference against its declaring model, keeping the cached metadata immutable. */
inline fun <reified Owner : KPojo> compiledQualifiedColumn(name: String): Field {
    val type = typeOf<Owner>()
    return checkNotNull(kPojoFieldMapCache[type]?.get(name)) { "Missing field $type.$name" }.copy()
}
