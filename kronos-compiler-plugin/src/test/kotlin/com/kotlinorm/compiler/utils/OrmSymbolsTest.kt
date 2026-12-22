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
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrmSymbolsTest {
    @Test
    fun filterRequiresAnOrmOwnerOrAnExactExtensionId() {
        assertTrue(CallableId(SelectPackageFqName, FilterFunctionName).isOrmOperation())
        assertTrue(CallableId(SelectClauseClassId, FilterFunctionName).isOrmOperation())
        val nestedPackage = SelectPackageFqName.child(Name.identifier("custom"))
        assertFalse(CallableId(nestedPackage, FilterFunctionName).isOrmOperation())
        val customQuery = ClassId.topLevel(SelectPackageFqName.child(Name.identifier("UserQuery")))
        assertFalse(CallableId(customQuery, FilterFunctionName).isOrmOperation())
    }

    @Test
    fun onlyEntityFilterCanFeedAMutation() {
        val filter = CallableId(SelectPackageFqName, FilterFunctionName)
        assertTrue(filter.isWriteFilter(FilteredRowsClassId))
        assertFalse(filter.isWriteFilter(SelectClauseClassId))
        assertFalse(CallableId(SelectClauseClassId, FilterFunctionName).isWriteFilter(FilteredRowsClassId))
        assertFalse(CallableId(FqName("example"), FilterFunctionName).isWriteFilter(FilteredRowsClassId))
    }

    @Test
    fun mutationWhereRequiresBothTheClauseAndTheOperation() {
        assertTrue(CallableId(UpdateClauseClassId, WhereFunctionName).isWriteFilter(null))
        assertTrue(CallableId(DeleteClauseClassId, WhereFunctionName).isWriteFilter(null))
        assertFalse(CallableId(SelectClauseClassId, WhereFunctionName).isWriteFilter(null))
        assertFalse(CallableId(UpdateClauseClassId, UpdateFunctionName).isWriteFilter(null))
    }

    @Test
    fun standardTakeIfDoesNotGateASqlPredicate() {
        val takeIf = Name.identifier("takeIf")
        assertEquals(PredicateGate.INCLUDE_IF, PredicateGate.resolve(CallableId(KTableForConditionClassId, takeIf)))
        assertNull(PredicateGate.resolve(CallableId(FqName("kotlin"), takeIf)))
    }

    @Test
    fun onlyDslScopesCanModifyAnAggregate() {
        assertEquals(SqlModifier.FILTER, SqlModifier.resolve(KTableForSelectFqName, "filter"))
        assertNull(SqlModifier.resolve(FqName("kotlin.collections.List"), "filter"))
        assertNull(SqlModifier.resolve(null, "filter"))
    }
}
