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

// Keep the public inline body executable when a runtime selector is absent or incompatible.
@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package selectorcontract

import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.select
import com.kotlinorm.utils.generatedScalarTypeInfo
import kotlin.reflect.KType
import kotlin.reflect.typeOf

class Measurement(var reading: Int = 0) : KPojo

// A public inline body preserves the original calls. The test extension inspects their real FIR2IR operands.
inline fun selectReading(source: () -> Measurement) = source().select()
inline fun selectExplicitType(source: () -> Measurement) =
    source().select<Measurement, Measurement>(typeOf<Measurement>())
inline fun firstReading(source: () -> Measurement, db: KronosDataSourceWrapper) =
    source().select().cascade(false).firstOrNull<Int>(db, generatedScalarTypeInfo("kotlin.Int", true, false))
inline fun allReadings(source: () -> Measurement, db: KronosDataSourceWrapper) =
    source().select().cascade(false).toList<Int>(db, generatedScalarTypeInfo("kotlin.Int", false, true))

// Each candidate violates a distinct part of the optional selectWithType signature.
internal fun Measurement.alternativeNoType(a: KType, b: KType, f: (Any, Any) -> Any) = Unit
internal fun <T> T.alternativeArity(a: KType, f: (Any, Any) -> Any) = Unit
internal fun <T> alternativeReceiver(row: T, a: KType, b: KType, f: (Any, Any) -> Any) = Unit
internal fun <T> Measurement.alternativeConcrete(a: KType, b: KType, f: (Any, Any) -> Any) = Unit
internal fun <T> T.alternativeCallback(a: KType, b: KType, f: (Any) -> Any) = Unit
internal fun <T> T.alternativeNullable(a: KType, b: String, f: (Any, Any) -> Any) = Unit

private object Readings : KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    override fun first(task: KAtomicQueryTask): Any? {
        check(task.targetType == typeOf<Int?>())
        check(task.targetTypeInfo === generatedScalarTypeInfo("kotlin.Int", true, false))
        return null
    }

    override fun toList(task: KAtomicQueryTask): List<Any?> {
        check(task.targetType == typeOf<Int>())
        check(task.targetTypeInfo === generatedScalarTypeInfo("kotlin.Int", false, true))
        return listOf(4, 7)
    }
}

fun box(): String {
    var calls = 0
    val reading = Measurement(77)
    val source = { calls++; reading }
    check(selectReading(source).cascade(false).build(Readings).atomicTask.targetType == typeOf<Measurement>())
    check(selectExplicitType(source).cascade(false).build(Readings).atomicTask.targetType == typeOf<Measurement>())
    check(firstReading(source, Readings) == null)
    check(allReadings(source, Readings) == listOf(4, 7))
    return if (calls == 4) "OK" else "Fail: source was evaluated $calls times"
}
