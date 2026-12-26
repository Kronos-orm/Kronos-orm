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

// Preserve explicit descriptor values and side effects on scalar terminal calls.
@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.select
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.utils.generatedScalarTypeInfo
import kotlin.reflect.typeOf

class SampleMetric(var value: Long = 0) : KPojo

private val events = mutableListOf<String>()
private object Metrics : KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    lateinit var latest: KAtomicQueryTask
    override fun first(task: KAtomicQueryTask): Any? {
        latest = task
        events += "first"
        return if (task.targetType.isMarkedNullable) null else 51L
    }
    override fun toList(task: KAtomicQueryTask): List<Any?> {
        latest = task
        events += "list"
        return listOf(2L, 9L)
    }
}

private fun source() = SampleMetric().also { events += "source" }
private fun database(): KronosDataSourceWrapper = Metrics.also { events += "wrapper" }
private fun <T> argument(value: T): T = value.also { events += "argument" }

private fun verifyDynamicOperands(marker: Boolean) {
    events.clear()
    val key = source().select().cascade(false).first<Long>(
        database(), generatedScalarTypeInfo(argument("kotlin.Long"), false, false)
    )
    check(key == 51L && events == listOf("source", "wrapper", "argument", "first")) { events }
    check(Metrics.latest.targetTypeInfo === generatedScalarTypeInfo("kotlin.Long", false, false))

    events.clear()
    val nullable = source().select().cascade(false).firstOrNull<Long>(
        database(), generatedScalarTypeInfo("kotlin.Long", argument(true), false)
    )
    check(nullable == null && events == listOf("source", "wrapper", "argument", "first")) { events }
    check(Metrics.latest.targetType == typeOf<Long?>())
    check(Metrics.latest.targetTypeInfo === generatedScalarTypeInfo("kotlin.Long", true, false))

    events.clear()
    val rows = source().select().cascade(false).toList<Long>(
        database(), generatedScalarTypeInfo("kotlin.Long", false, argument(marker))
    )
    check(rows == listOf(2L, 9L) && events == listOf("source", "wrapper", "argument", "list")) { events }
    check(Metrics.latest.targetTypeInfo === generatedScalarTypeInfo("kotlin.Long", false, marker))
}

/** Caller-provided descriptors take precedence, including an explicit null or a different classifier. */
private fun verifyOverrides() {
    val query = SampleMetric().select().cascade(false)
    check(query.first<Long>(Metrics, targetTypeInfo = null) == 51L)
    check(Metrics.latest.targetTypeInfo == null)
    val custom = StaticTypeInfo(StaticTypeRef("kotlin.Long", false))
    check(query.toList<Long>(Metrics, argument(custom)) == listOf(2L, 9L))
    check(Metrics.latest.targetTypeInfo === custom)
    check(query.first<Long>(Metrics, generatedScalarTypeInfo("kotlin.Int", false, false)) == 51L)
    check(Metrics.latest.targetType == typeOf<Long>())
    check(Metrics.latest.targetTypeInfo === generatedScalarTypeInfo("kotlin.Int", false, false))
    check(query.firstOrNull<Long>(Metrics, generatedScalarTypeInfo("kotlin.Long", false, true)) == null)
    check(Metrics.latest.targetType == typeOf<Long?>())
    check(Metrics.latest.targetTypeInfo === generatedScalarTypeInfo("kotlin.Long", false, true))
}

/** An unsupported literal must throw at the call, never in a shared holder initializer. */
private fun verifyFailureOrder() {
    events.clear()
    val failure = runCatching {
        source().select().cascade(false).first<Long>(database(), generatedScalarTypeInfo("other.Long", false, true))
    }.exceptionOrNull()
    check(failure is IllegalStateException && events == listOf("source", "wrapper")) { "$failure, $events" }
}

fun box(): String {
    verifyDynamicOperands(false)
    verifyDynamicOperands(true)
    verifyOverrides()
    verifyFailureOrder()
    check(SampleMetric().select().cascade(false).first<Long>(Metrics) == 51L)
    val metadata = Metrics.latest.targetTypeInfo
    if (metadata?.type != StaticTypeRef("kotlin.Long", false)) return "Fail: wrong inferred descriptor $metadata"
    return "OK"
}
