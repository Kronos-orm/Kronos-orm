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

import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.interfaces.KPojo

data class Counter(var id: Int? = null, var count: Int? = null, var debt: Int? = null) : KPojo

/**
 * A set callback supplies its assignment and increment values in source order. A counter makes
 * double evaluation observable, including when the last increment is in a nested lambda.
 */
fun box(): String {
    var calls = 0
    fun next(): Int = ++calls
    val row = Counter()
    var result = "Fail: callback did not run"
    row.afterSet {
        it.id = next()
        it.count += next()
        run { it.debt -= next() }
        // The setter and the recorded SQL parameter share the first evaluation.
        result = when {
            row.id != 1 || fieldParamMap.values.singleOrNull() != 1 -> "Fail: setter was ${row.id}, values were $fieldParamMap"
            fields.map { field -> field.name } != listOf("id", "count", "debt") -> "Fail: fields were $fields"
            plusAssignFields.singleOrNull()?.second != 2 -> "Fail: plus was $plusAssignFields"
            minusAssignFields.singleOrNull()?.second != 3 -> "Fail: minus was $minusAssignFields"
            else -> "OK"
        }
    }
    if (calls != 3) return "Fail: expected three calls, observed $calls"
    return result
}
