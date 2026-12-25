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

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.types.ToSelect

data class PrimitiveRow(
    val enabled: Boolean = true,
    val tiny: Byte = 1,
    val small: Short = 2,
    val count: Int = 3,
    val total: Long = 4L,
    val letter: Char = 'x',
    val ratio: Float = 5f,
    val cost: Double = 6.0
) : KPojo

/**
 * A stored selector must record its field without reading the row's nonzero value.
 * Invoking each typed function directly also checks the generated JVM unboxing path.
 */
fun box(): String {
    val row = PrimitiveRow()
    val scope = KTableForSelect<PrimitiveRow>()
    val enabled: ToSelect<PrimitiveRow, Boolean> = { it.enabled }
    val tiny: ToSelect<PrimitiveRow, Byte> = { it.tiny }
    val small: ToSelect<PrimitiveRow, Short> = { it.small }
    val count: ToSelect<PrimitiveRow, Int> = { it.count }
    val total: ToSelect<PrimitiveRow, Long> = { it.total }
    val letter: ToSelect<PrimitiveRow, Char> = { it.letter }
    val ratio: ToSelect<PrimitiveRow, Float> = { it.ratio }
    val cost: ToSelect<PrimitiveRow, Double> = { it.cost }

    // An erased null or an incorrectly boxed Int cannot satisfy the declared primitive type.
    check(!enabled!!(scope, row))
    check(tiny!!(scope, row) == 0.toByte())
    check(small!!(scope, row) == 0.toShort())
    check(count!!(scope, row) == 0)
    check(total!!(scope, row) == 0L)
    check(letter!!(scope, row).code == 0)
    check(ratio!!(scope, row) == 0f)
    check(cost!!(scope, row) == 0.0)
    val expected = listOf("enabled", "tiny", "small", "count", "total", "letter", "ratio", "cost")
    check(scope.fields.map { it.name } == expected) { scope.fields }
    return "OK"
}
