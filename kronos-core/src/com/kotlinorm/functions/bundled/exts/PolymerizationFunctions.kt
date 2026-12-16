package com.kotlinorm.functions.bundled.exts
import com.kotlinorm.functions.FunctionHandler
import com.kotlinorm.functions.SqlAggregateScope
expect object PolymerizationFunctions {
    /** AVG mapped as Double; floating-point precision applies. */
    fun FunctionHandler.avgDouble(x: Number?): Double?


    fun FunctionHandler.count(): Long?
    fun FunctionHandler.count(x: Any?): Long?
    fun FunctionHandler.sum(x: Byte?): Long?
    fun FunctionHandler.sum(x: Short?): Long?
    fun FunctionHandler.sum(x: Int?): Long?
    fun FunctionHandler.sum(x: Long?): Long?
    fun FunctionHandler.sum(x: Float?): Double?
    fun FunctionHandler.sum(x: Double?): Double?
    fun <T : Comparable<T>> FunctionHandler.max(x: T?): T?
    fun FunctionHandler.max(x: Any?): Any?
    fun <T : Comparable<T>> FunctionHandler.min(x: T?): T?
    fun FunctionHandler.min(x: Any?): Any?
    fun FunctionHandler.groupConcat(x: Any?): Any?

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
    fun SqlAggregateScope.groupConcat(x: Any?): Any?
}
