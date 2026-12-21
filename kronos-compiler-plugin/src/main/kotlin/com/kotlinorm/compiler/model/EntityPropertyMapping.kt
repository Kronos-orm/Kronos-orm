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

package com.kotlinorm.compiler.model

/** Operation names match Core's IgnoreAction without loading application classes in the compiler. */
internal enum class MappingAction {
    ALL, TO_MAP, FROM_MAP, SELECT, CASCADE_SELECT
}

/**
 * @Ignore([TO_MAP]) affects object conversion alone. Both compiler stages use these rules
 * so an omitted map entry cannot accidentally become a cascade relationship.
 */
internal data class EntityPropertyMapping(
    val ignored: Set<String>,
    val serialized: Boolean,
    val cascade: Boolean,
) {
    /** ALL removes the field from metadata as well as both directions of map conversion. */
    fun ignores(action: MappingAction): Boolean = MappingAction.ALL.name in ignored || action.name in ignored

    /** Explicit cascade wins over serialization. Serialization stores an entity as one value. */
    fun isColumn(isRelation: Boolean): Boolean =
        !ignores(MappingAction.ALL) && !cascade && (serialized || !isRelation)
}
