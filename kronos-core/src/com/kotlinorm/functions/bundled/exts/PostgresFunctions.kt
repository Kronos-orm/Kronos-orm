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

import com.kotlinorm.functions.FunctionHandler
import com.kotlinorm.functions.SqlScalarScope

@Suppress("unused")
object PostgresFunctions {
    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: Iterable<*>?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: Iterable<*>?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: Array<*>?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: Array<*>?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: IntArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: IntArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: LongArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: LongArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: ShortArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: ShortArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: Byte?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: Byte?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: FloatArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: FloatArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: DoubleArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: DoubleArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.any(x: BooleanArray?): Any? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.all(x: BooleanArray?): Any? = null

    fun SqlScalarScope.any(x: Iterable<*>?): Any? = null
    fun SqlScalarScope.all(x: Iterable<*>?): Any? = null
    fun SqlScalarScope.any(x: Array<*>?): Any? = null
    fun SqlScalarScope.all(x: Array<*>?): Any? = null
    fun SqlScalarScope.any(x: IntArray?): Any? = null
    fun SqlScalarScope.all(x: IntArray?): Any? = null
    fun SqlScalarScope.any(x: LongArray?): Any? = null
    fun SqlScalarScope.all(x: LongArray?): Any? = null
    fun SqlScalarScope.any(x: ShortArray?): Any? = null
    fun SqlScalarScope.all(x: ShortArray?): Any? = null
    fun SqlScalarScope.any(x: Byte?): Any? = null
    fun SqlScalarScope.all(x: Byte?): Any? = null
    fun SqlScalarScope.any(x: FloatArray?): Any? = null
    fun SqlScalarScope.all(x: FloatArray?): Any? = null
    fun SqlScalarScope.any(x: DoubleArray?): Any? = null
    fun SqlScalarScope.all(x: DoubleArray?): Any? = null
    fun SqlScalarScope.any(x: BooleanArray?): Any? = null
    fun SqlScalarScope.all(x: BooleanArray?): Any? = null
}
