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

@file:OptIn(UnresolvedExpressionTypeAccess::class)

package com.kotlinorm.compiler.fir

import com.kotlinorm.compiler.fir.generators.intrinsicOperands
import com.kotlinorm.compiler.fir.utils.castOperandOrNull
import com.kotlinorm.compiler.fir.utils.isMembershipSource
import com.kotlinorm.compiler.fir.utils.isQuery
import com.kotlinorm.compiler.fir.utils.projectionArguments
import com.kotlinorm.compiler.fir.utils.resolvedCollectionArguments
import com.kotlinorm.compiler.fir.utils.withoutCasts
import com.kotlinorm.compiler.utils.SelectClauseClassId
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.expressions.builder.buildFunctionCall
import org.jetbrains.kotlin.fir.expressions.builder.buildLiteralExpression
import org.jetbrains.kotlin.fir.expressions.builder.buildTypeOperatorCall
import org.jetbrains.kotlin.fir.references.builder.buildSimpleNamedReference
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.ConstantValueKind
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FirOperandTest {
    private val value = buildLiteralExpression(null, ConstantValueKind.String, "id", setType = true)
    private val string = StandardClassIds.String.constructClassLikeType(emptyArray(), false)

    private fun operation(operator: FirOperation, vararg operands: FirExpression) = buildTypeOperatorCall {
        operation = operator
        conversionTypeRef = buildResolvedTypeRef { coneType = string }
        argumentList = intrinsicOperands(*operands)
    }

    private fun call(function: String, owner: FirExpression? = null, returnId: ClassId? = null) = buildFunctionCall {
        calleeReference = buildSimpleNamedReference { name = Name.identifier(function) }
        explicitReceiver = owner
        coneTypeOrNull = returnId?.constructClassLikeType(emptyArray(), false)
        argumentList = intrinsicOperands(value)
    }

    @Test
    fun nestedCastsStopAtTypeChecksAndIncompleteCalls() {
        val checked = operation(FirOperation.IS, value)
        val cast = operation(FirOperation.AS, checked)
        assertSame(checked, operation(FirOperation.SAFE_AS, cast).withoutCasts())
        assertNull(checked.castOperandOrNull())
        assertNull(operation(FirOperation.AS).castOperandOrNull())
        assertNull(operation(FirOperation.SAFE_AS, value, checked).castOperandOrNull())
    }

    @Test
    fun onlyUnqualifiedBracketsCanSupplyProvisionalColumns() {
        assertSame(value, call("get").projectionArguments()?.single())
        assertNull(call("get", value).projectionArguments())
        assertNull(call("custom").projectionArguments())
        assertNull(value.projectionArguments())
    }

    @Test
    fun provisionalFactoryNamesCannotAuthorizeSqlRewriting() {
        val provisional = call("listOf")
        assertSame(value, provisional.projectionArguments()?.single())
        assertNull(provisional.resolvedCollectionArguments(emptySet()))
    }

    @Test
    fun membershipRequiresAResolvedContainerOrQuery() {
        val unresolved = call("rows")
        assertFalse(unresolved.isQuery())
        assertFalse(unresolved.isMembershipSource())
        assertFalse(value.isMembershipSource())
        assertTrue(call("rows", returnId = SelectClauseClassId).isMembershipSource())
        assertTrue(call("values", returnId = StandardClassIds.Array).isMembershipSource())
        assertTrue(call("values", returnId = StandardClassIds.List).isMembershipSource())
    }
}
