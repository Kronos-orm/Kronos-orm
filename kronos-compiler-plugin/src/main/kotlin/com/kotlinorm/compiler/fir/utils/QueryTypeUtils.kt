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

package com.kotlinorm.compiler.fir.utils

import com.kotlinorm.compiler.utils.CursorPageQueryClassId
import com.kotlinorm.compiler.utils.FilteredRowsClassId
import com.kotlinorm.compiler.utils.JoinedSelectQueryClassId
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.OffsetPageQueryClassId
import com.kotlinorm.compiler.utils.SelectClauseClassId
import com.kotlinorm.compiler.utils.UnionClauseClassId
import com.kotlinorm.compiler.utils.isJoinSourceClassId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.ClassId

private val selectedTypeArgumentIndexByClassId = mapOf(
    SelectClauseClassId to 1,
    CursorPageQueryClassId to 0,
    JoinedSelectQueryClassId to 1,
    KSelectableClassId to 0,
    UnionClauseClassId to 0,
    OffsetPageQueryClassId to 0
)

internal fun ConeClassLikeType.selectedTypeArgumentOrNull(selectFromIndex: Int = 0): ConeKotlinType? {
    val selectedArgumentIndex = selectedTypeArgumentIndexByClassId[lookupTag.classId]
        ?: when {
            lookupTag.classId == FilteredRowsClassId -> 0
            lookupTag.classId.isJoinSourceClassId() -> selectFromIndex
            else -> return null
        }
    return (typeArguments.getOrNull(selectedArgumentIndex) as? ConeKotlinTypeProjection)?.type
}

internal fun ClassId.isSelectableType() = this in selectedTypeArgumentIndexByClassId

/** Read the query in a scalar cast such as subquery as Int?, without casting the query object. */
@OptIn(UnresolvedExpressionTypeAccess::class)
internal fun FirExpression.queryOperandOfCast(session: FirSession): FirExpression? =
    castOperandOrNull()?.takeIf { it.isSelectableQuery(session, nullable = true) }

private val selectableQuery = KSelectableClassId.constructClassLikeType(arrayOf(ConeStarProjection), false)
private val nullableSelectableQuery = KSelectableClassId.constructClassLikeType(arrayOf(ConeStarProjection), true)

/** A bottom or error type provides no evidence that an expression represents a query. */
@OptIn(UnresolvedExpressionTypeAccess::class)
internal fun FirExpression.isSelectableQuery(session: FirSession, nullable: Boolean): Boolean {
    val type = resolvedType.fullyExpandedType(session)
    return !type.isBottomOrErrorType() && type.isSubtypeOf(
        if (nullable) nullableSelectableQuery else selectableQuery, session
    )
}
