package com.kotlinorm.functions

import com.kotlinorm.functions.bundled.exts.MathFunctions
import com.kotlinorm.functions.bundled.exts.PostgresFunctions
import com.kotlinorm.functions.bundled.exts.StringFunctions
import kotlin.test.Test
import kotlin.test.assertEquals

class BundledFunctionStubTest {
    private val scope = object : SqlScalarScope {}

    @Test
    fun `bin stub has a binary text result type`() {
        val value: String? = with(MathFunctions) { scope.bin(1) }

        assertEquals(null, value)
    }

    @Test
    fun `math function runtime stubs return null`() {
        val values = with(MathFunctions) {
            listOf(
                scope.abs(1),
                scope.bin(1),
                scope.ceil(1),
                scope.exp(1),
                scope.floor(1),
                scope.greatest(1, 2, 3),
                scope.least(1, 2, 3),
                scope.ln(1),
                scope.log(10, 2),
                scope.mod(10, 3),
                scope.pi(),
                scope.rand(),
                scope.round(10, 2),
                scope.sign(-1),
                scope.sqrt(4),
                scope.trunc(10, 2),
                scope.add(1, 2, 3),
                scope.sub(1, 2, 3),
                scope.mul(1, 2, 3),
                scope.div(1, 2, 3)
            )
        }

        assertEquals(List(20) { null }, values)
    }

    @Test
    fun `string function runtime stubs return null`() {
        val values = with(StringFunctions) {
            listOf(
                scope.length("abc"),
                scope.upper("abc"),
                scope.lower("ABC"),
                scope.substr("abc", 1, 2),
                scope.replace("abc", "a", "b"),
                scope.left("abc", 1),
                scope.right("abc", 1),
                scope.repeat("abc", 2),
                scope.reverse("abc"),
                scope.trim(" abc "),
                scope.ltrim(" abc"),
                scope.rtrim("abc "),
                scope.concat("a", "b", "c"),
                scope.join(",", "a", "b", "c")
            )
        }

        assertEquals(List(14) { null }, values)
    }

    @Test
    fun `postgres any all runtime stubs return null`() {
        val values = with(PostgresFunctions) {
            listOf(
                scope.any(listOf(1)),
                scope.all(listOf(1)),
                scope.any(arrayOf(1)),
                scope.all(arrayOf(1)),
                scope.any(intArrayOf(1)),
                scope.all(intArrayOf(1)),
                scope.any(longArrayOf(1L)),
                scope.all(longArrayOf(1L)),
                scope.any(shortArrayOf(1)),
                scope.all(shortArrayOf(1)),
                scope.any(1.toByte()),
                scope.all(1.toByte()),
                scope.any(floatArrayOf(1f)),
                scope.all(floatArrayOf(1f)),
                scope.any(doubleArrayOf(1.0)),
                scope.all(doubleArrayOf(1.0)),
                scope.any(booleanArrayOf(true)),
                scope.all(booleanArrayOf(true))
            )
        }

        assertEquals(List(18) { null }, values)
    }
}
