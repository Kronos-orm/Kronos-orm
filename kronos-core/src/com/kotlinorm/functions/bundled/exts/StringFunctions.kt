package com.kotlinorm.functions.bundled.exts

import com.kotlinorm.functions.FunctionHandler
import com.kotlinorm.functions.SqlScalarScope

@Suppress("unused")
object StringFunctions {
    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.length(x: String?): Int? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.upper(x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.lower(x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.substr(x: String?, y: Int?, z: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.replace(x: String?, y: String?, z: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.left(x: String?, y: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.right(x: String?, y: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.repeat(x: String?, y: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.reverse(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.trim(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.ltrim(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.rtrim(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.concat(vararg x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.join(x: String?, vararg y: String?): String? = null

    fun SqlScalarScope.length(x: String?): Int? = null
    fun SqlScalarScope.upper(x: String?): String? = null
    fun SqlScalarScope.lower(x: String?): String? = null
    fun SqlScalarScope.substr(x: String?, y: Int?, z: Int?): Any? = null
    fun SqlScalarScope.replace(x: String?, y: String?, z: String?): Any? = null
    fun SqlScalarScope.left(x: String?, y: Int?): Any? = null
    fun SqlScalarScope.right(x: String?, y: Int?): Any? = null
    fun SqlScalarScope.repeat(x: String?, y: Int?): Any? = null
    fun SqlScalarScope.reverse(x: String?): Any? = null
    fun SqlScalarScope.trim(x: String?): Any? = null
    fun SqlScalarScope.ltrim(x: String?): Any? = null
    fun SqlScalarScope.rtrim(x: String?): Any? = null
    fun SqlScalarScope.concat(vararg x: String?): String? = null
    fun SqlScalarScope.join(x: String?, vararg y: String?): String? = null
}
