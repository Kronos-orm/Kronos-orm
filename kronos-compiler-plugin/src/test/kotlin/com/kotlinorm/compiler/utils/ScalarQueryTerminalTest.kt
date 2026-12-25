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

import com.kotlinorm.compiler.fir.utils.ScalarQueryTerminal
import com.kotlinorm.compiler.fir.utils.isQueryTake
import com.kotlinorm.compiler.fir.utils.scalarQueryTerminal
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScalarQueryTerminalTest {
    private val first = Name.identifier("first")
    private val nullable = Name.identifier("firstOrNull")
    private val find = Name.identifier("find")
    private val userPackage = FqName("example")

    @Test
    fun onlyBareMembersRepresentScalarFirstResults() {
        for (owner in SelectableQueryClassIds) {
            assertEquals(ScalarQueryTerminal.FIRST, CallableId(owner, first).scalarQueryTerminal(0))
            assertEquals(ScalarQueryTerminal.FIRST_OR_NULL, CallableId(owner, nullable).scalarQueryTerminal(0))
            assertNull(CallableId(owner, first).scalarQueryTerminal(1))
            assertNull(CallableId(owner, nullable).scalarQueryTerminal(1))
            assertNull(CallableId(owner, find).scalarQueryTerminal(0))
        }
        assertNull(CallableId(userPackage, first).scalarQueryTerminal(0))
    }

    @Test
    fun findMustBeThePredicateExtension() {
        val predicate = CallableId(SelectPackageFqName, find)
        assertEquals(ScalarQueryTerminal.FIND, predicate.scalarQueryTerminal(1))
        assertNull(predicate.scalarQueryTerminal(0))
        assertNull(predicate.scalarQueryTerminal(2))
        assertNull(CallableId(userPackage, find).scalarQueryTerminal(1))
        assertNull(CallableId(SelectClauseClassId, find).scalarQueryTerminal(1))
    }

    @Test
    fun unrelatedTakeDoesNotProveTheScalarRowBound() {
        assertTrue(CallableId(SelectPackageFqName, SelectTakeFunctionName).isQueryTake())
        assertTrue(CallableId(SelectClauseClassId, SelectTakeFunctionName).isQueryTake())
        assertFalse(CallableId(SelectPackageFqName, first).isQueryTake())
        assertFalse(CallableId(userPackage, SelectTakeFunctionName).isQueryTake())
        assertFalse(CallableId(JoinSourceClassId, SelectTakeFunctionName).isQueryTake())
    }
}
