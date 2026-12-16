package com.kotlinorm.functions.bundled.exts
import com.kotlinorm.functions.SqlAggregateScope
import com.kotlinorm.functions.SqlOrderedAggregateScope
actual object PolymerizationFunctions {
    /** AVG mapped as Double; floating-point precision applies. */
    actual fun SqlAggregateScope.avgDouble(x: Number?): Double? = null

    actual fun SqlAggregateScope.count(): Long? = null
    actual fun SqlAggregateScope.count(x: Any?): Long? = null
    actual fun SqlAggregateScope.sum(x: Byte?): Long? = null
    actual fun SqlAggregateScope.sum(x: Short?): Long? = null
    actual fun SqlAggregateScope.sum(x: Int?): Long? = null
    actual fun SqlAggregateScope.sum(x: Long?): Long? = null
    actual fun SqlAggregateScope.sum(x: Float?): Double? = null
    actual fun SqlAggregateScope.sum(x: Double?): Double? = null
    actual fun <T : Comparable<T>> SqlAggregateScope.max(x: T?): T? = null
    actual fun SqlAggregateScope.max(x: Any?): Any? = null
    actual fun <T : Comparable<T>> SqlAggregateScope.min(x: T?): T? = null
    actual fun SqlAggregateScope.min(x: Any?): Any? = null
    actual fun SqlOrderedAggregateScope.groupConcat(x: Any?): Any? = null
}
