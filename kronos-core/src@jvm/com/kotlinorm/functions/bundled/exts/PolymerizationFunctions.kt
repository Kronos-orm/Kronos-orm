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

package com.kotlinorm.functions.bundled.exts

import com.kotlinorm.functions.SqlAggregateScope
import com.kotlinorm.functions.SqlOrderedAggregateScope
import java.math.BigDecimal

@Suppress("unused")
actual object PolymerizationFunctions {
    /** AVG mapped as Double; floating-point precision applies. */
    actual fun SqlAggregateScope.avgDouble(x: Number?): Double? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.count(): Long? = null
    actual fun SqlAggregateScope.count(x: Any?): Long? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.sum(x: Byte?): Long? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.sum(x: Short?): Long? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.sum(x: Int?): Long? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.sum(x: Long?): Long? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.sum(x: Float?): Double? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.sum(x: Double?): Double? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlAggregateScope.sum(x: BigDecimal?): BigDecimal? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlAggregateScope.sum(x: Number?): BigDecimal? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlAggregateScope.sum(x: Any?): BigDecimal? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlAggregateScope.avg(x: Any?): BigDecimal? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun <T : Comparable<T>> SqlAggregateScope.max(x: T?): T? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.max(x: Any?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun <T : Comparable<T>> SqlAggregateScope.min(x: T?): T? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlAggregateScope.min(x: Any?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    actual fun SqlOrderedAggregateScope.groupConcat(x: Any?): Any? = null
}
