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

import com.kotlinorm.compiler.utils.KPojoClassId
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeErrorType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.isSubtypeOf
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Resolve aliases such as typealias Author = User before checking the entity contract.
 * KPojo? accepts nullable properties and bounded type parameters. Nothing and error types
 * cannot prove membership even though the type checker may accept them as subtypes.
 */
internal fun ConeKotlinType.isKPojoLikeType(session: FirSession): Boolean {
    val type = fullyExpandedType(session)
    if (type.isBottomOrErrorType()) return false
    return type.isSubtypeOf(KPojoClassId.constructClassLikeType(emptyArray(), true), session)
}

/** Inspect resolved parents so member generation applies to implementations and skips KPojo itself. */
internal fun FirClass.isKPojoClass(session: FirSession): Boolean =
    superTypeRefs.any { (it as? FirResolvedTypeRef)?.coneType?.isKPojoLikeType(session) == true }

/**
 * Named objects own real storage just like ordinary classes, even though the
 * platform factory must never construct another instance of a singleton.
 * Use the same eligibility check when declaring signatures and filling bodies.
 */
internal fun FirClass.canOwnEntityMembers(): Boolean =
    origin.fromSource && (classKind == ClassKind.CLASS || classKind == ClassKind.OBJECT ||
        classKind == ClassKind.ENUM_CLASS)

/** Neither Nothing nor Nothing? can identify a model or query, despite their subtype relations. */
internal fun ConeKotlinType.isBottomOrErrorType(): Boolean =
    this is ConeErrorType || (this as? ConeClassLikeType)?.lookupTag?.classId == StandardClassIds.Nothing

/**
 * Query descriptors and safe map decoding both need a concrete typeOf argument.
 * Expand aliases at each level so an alias cannot hide a type parameter or an error.
 * An explicit star is a valid wildcard, including inside another parameterized type.
 */
internal fun ConeKotlinType.isConcreteRuntimeType(session: FirSession): Boolean {
    val type = fullyExpandedType(session) as? ConeClassLikeType ?: return false
    return type !is ConeErrorType && type.typeArguments.all { argument ->
        argument == ConeStarProjection ||
            (argument as? ConeKotlinTypeProjection)?.type?.isConcreteRuntimeType(session) == true
    }
}
