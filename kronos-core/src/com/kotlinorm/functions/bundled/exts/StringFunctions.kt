package com.kotlinorm.functions.bundled.exts

import com.kotlinorm.functions.SqlScalarScope

@Suppress("unused")
object StringFunctions {
    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.length(x: String?): Int? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.upper(x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.lower(x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.substr(x: String?, y: Int?, z: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.replace(x: String?, y: String?, z: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.left(x: String?, y: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.right(x: String?, y: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.repeat(x: String?, y: Int?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.reverse(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.trim(x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.ltrim(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.rtrim(x: String?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.concat(vararg x: String?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun SqlScalarScope.join(x: String?, vararg y: String?): String? = null
}
