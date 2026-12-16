package com.kotlinorm.functions.bundled.exts
import com.kotlinorm.functions.SqlAggregateScope
import com.kotlinorm.functions.SqlOrderedAggregateScope
expect object PolymerizationFunctions {
    /** AVG mapped as Double; floating-point precision applies. */
    fun SqlAggregateScope.avgDouble(x: Number?): Double?

    fun SqlAggregateScope.count(): Long?
    fun SqlAggregateScope.count(x: Any?): Long?
    fun SqlAggregateScope.sum(x: Byte?): Long?
    fun SqlAggregateScope.sum(x: Short?): Long?
    fun SqlAggregateScope.sum(x: Int?): Long?
    fun SqlAggregateScope.sum(x: Long?): Long?
    fun SqlAggregateScope.sum(x: Float?): Double?
    fun SqlAggregateScope.sum(x: Double?): Double?
    fun <T : Comparable<T>> SqlAggregateScope.max(x: T?): T?
    fun SqlAggregateScope.max(x: Any?): Any?
    fun <T : Comparable<T>> SqlAggregateScope.min(x: T?): T?
    fun SqlAggregateScope.min(x: Any?): Any?
    fun SqlOrderedAggregateScope.groupConcat(x: Any?): Any?
}
