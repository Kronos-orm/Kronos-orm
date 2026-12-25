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

package com.kotlinorm.enums

/** Immutable operation exclusions. ALL covers every operation, including future ones. */
class IgnoreRules private constructor(private val mask: Int) {
    /** Check both bits at once so repeated projection and cascade checks allocate nothing. */
    operator fun contains(action: IgnoreAction): Boolean =
        mask.and(IgnoreAction.ALL.bit.or(action.bit)) != 0

    val isEmpty: Boolean get() = mask == 0

    companion object {
        private val ALL = IgnoreRules(IgnoreAction.ALL.bit)

        /** Fields without exclusions share this instance. */
        val NONE = IgnoreRules(0)

        /** Collapse duplicate targets when constructing field metadata. */
        fun of(vararg actions: IgnoreAction): IgnoreRules = fromAnnotation(actions)

        /** A missing target list on a present @Ignore annotation means ALL. */
        fun fromAnnotation(actions: Array<out IgnoreAction>?): IgnoreRules {
            if (actions == null) return ALL
            if (actions.isEmpty()) return NONE
            val mask = actions.fold(0) { bits, action -> bits or action.bit }
            return if (mask.and(IgnoreAction.ALL.bit) != 0) ALL else IgnoreRules(mask)
        }
    }
}

/** Ordinals are local to this runtime and never embedded in generated code. */
private val IgnoreAction.bit: Int get() = 1 shl ordinal
