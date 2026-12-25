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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.Name

/** The DSL exposes these as properties (row.age.gt), never as functions taking a value.
 * A user extension such as row.age.gt(18) can resolve in Kotlin yet contribute no SQL.
 * Keep the write diagnostic and both lowering paths on the same vocabulary.
 */
internal enum class ComparisonProperty(val spelling: String, val sqlOperator: String) {
    EQUAL("eq", "EQ"),
    NOT_EQUAL("neq", "NOT_EQ"),
    GREATER("gt", "GT"),
    GREATER_OR_EQUAL("ge", "GT_EQ"),
    LESS("lt", "LT"),
    LESS_OR_EQUAL("le", "LT_EQ");

    companion object {
        private val byName = entries.associateBy { Name.identifier(it.spelling) }

        fun matches(name: Name) = name in byName
    }
}

private fun conditionMember(name: String) = CallableId(KTableForConditionClassId, Name.identifier(name))

/** The operand of .value is evaluated in Kotlin, even if its owner is an entity. */
internal val KotlinValueOperand = conditionMember("value")

/** Only the receiver is a SQL predicate. The Boolean argument controls whether to include it. */
internal enum class PredicateGate(val spelling: String) {
    INCLUDE_IF("takeIf"),
    EXCLUDE_IF("takeUnless");

    companion object {
        private val byId = entries.associateBy { conditionMember(it.spelling) }

        fun resolve(id: CallableId?): PredicateGate? = byId[id]
    }
}
