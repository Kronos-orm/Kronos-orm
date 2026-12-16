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
object MathFunctions {
    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.abs(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.bin(x: Number?): String? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.ceil(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.exp(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.floor(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.greatest(vararg x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.least(vararg x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.ln(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.log(x: Number?, y: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.mod(x: Number?, y: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter")
    fun FunctionHandler.pi(): Number? = null

    @Suppress("unused", "UnusedReceiverParameter")
    fun FunctionHandler.rand(): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.round(x: Number?, y: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.sign(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.sqrt(x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.trunc(x: Number?, y: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.add(vararg x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.sub(vararg x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.mul(vararg x: Number?): Number? = null

    @Suppress("unused", "UnusedReceiverParameter", "UNUSED_PARAMETER")
    fun FunctionHandler.div(vararg x: Number?): Number? = null

    fun SqlScalarScope.abs(x: Number?): Number? = null
    fun SqlScalarScope.bin(x: Number?): String? = null
    fun SqlScalarScope.ceil(x: Number?): Number? = null
    fun SqlScalarScope.exp(x: Number?): Number? = null
    fun SqlScalarScope.floor(x: Number?): Number? = null
    fun SqlScalarScope.greatest(vararg x: Number?): Number? = null
    fun SqlScalarScope.least(vararg x: Number?): Number? = null
    fun SqlScalarScope.ln(x: Number?): Number? = null
    fun SqlScalarScope.log(x: Number?, y: Number?): Number? = null
    fun SqlScalarScope.mod(x: Number?, y: Number?): Number? = null
    fun SqlScalarScope.pi(): Number? = null
    fun SqlScalarScope.rand(): Number? = null
    fun SqlScalarScope.round(x: Number?, y: Number?): Number? = null
    fun SqlScalarScope.sign(x: Number?): Number? = null
    fun SqlScalarScope.sqrt(x: Number?): Number? = null
    fun SqlScalarScope.trunc(x: Number?, y: Number?): Number? = null
    fun SqlScalarScope.add(vararg x: Number?): Number? = null
    fun SqlScalarScope.sub(vararg x: Number?): Number? = null
    fun SqlScalarScope.mul(vararg x: Number?): Number? = null
    fun SqlScalarScope.div(vararg x: Number?): Number? = null
}
