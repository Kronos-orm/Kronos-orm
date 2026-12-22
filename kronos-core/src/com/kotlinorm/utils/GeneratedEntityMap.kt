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

package com.kotlinorm.utils

/**
 * Allocate one fresh, insertion-ordered snapshot for a generated KPojo.toDataMap().
 * The compiler provides a capacity hint based on the exported properties. The map
 * remains mutable and can grow when a caller adds values after the export.
 *
 * Keep this helper accessible to generated code in other modules. Inlining lets
 * each platform select its own LinkedHashMap implementation without the compiler
 * plugin resolving JVM type aliases or platform-specific constructors.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun generatedEntityMap(capacity: Int): MutableMap<String, Any?> = LinkedHashMap(capacity)
