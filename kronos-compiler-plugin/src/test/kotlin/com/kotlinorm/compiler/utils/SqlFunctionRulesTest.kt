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

import org.jetbrains.kotlin.name.FqName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class SqlFunctionRulesTest {
    private class Call(val modifier: SqlModifier? = null, val target: Call? = null)

    @Test
    fun orderAliasesBelongOnlyToKronosScopes() {
        for (name in listOf("orderBy", "sortedBy", "sortedByDescending")) {
            assertEquals(SqlModifier.ORDER, SqlModifier.resolve(KTableForSelectFqName, name))
            assertEquals(SqlModifier.ORDER, SqlModifier.resolve(KTableForSortFqName, name))
            assertNull(SqlModifier.resolve(FqName("kotlin.collections"), name))
            assertNull(SqlModifier.resolve(null, name))
        }
        assertNull(SqlModifier.resolve(KTableForSelectFqName, "sortedWith"))
    }

    @Test
    fun orderedSetRequiresWithinGroupAndDoesNotAcceptWindowOrdering() {
        val orderedSet = FunctionKind.resolve(FqName("com.kotlinorm.functions.SqlOrderedSetScope"))
        assertEquals(SqlModifier.WITHIN, orderedSet.required)
        assertEquals(setOf(SqlModifier.WITHIN, SqlModifier.FILTER), orderedSet.allowed)
        assertEquals(FunctionKind.OTHER, FunctionKind.resolve(FqName("example.SqlOrderedSetScope")))
        assertEquals(FunctionKind.OTHER, FunctionKind.resolve(null))
    }

    @Test
    fun duplicateFilterKeepsTheInnerCallForDiagnostics() {
        val aggregate = Call()
        val inner = Call(SqlModifier.FILTER, aggregate)
        val outer = Call(SqlModifier.OVER, Call(SqlModifier.FILTER, inner))
        val chain = SqlCallChain(outer, Call::modifier, Call::target)
        assertSame(inner, chain.duplicate)
        assertSame(aggregate, chain.base)
        assertEquals(listOf(SqlModifier.OVER, SqlModifier.FILTER), chain.parts.keys.toList())
    }

    @Test
    fun incompleteReceiverInEditorEndsTraversal() {
        val partial = Call(SqlModifier.OVER)
        val chain = SqlCallChain(partial, Call::modifier, Call::target)
        assertSame(partial, chain.base)
        assertSame(partial, chain.parts[SqlModifier.OVER])
        assertNull(chain.duplicate)
    }
}
