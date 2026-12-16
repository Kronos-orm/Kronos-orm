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

// SQL aggregate and window restrictions are checked on SQL receivers.
import com.kotlinorm.annotations.Table
import com.kotlinorm.functions.bundled.exts.MathFunctions.abs
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.sum
import com.kotlinorm.functions.bundled.exts.WindowFunctions.rowNumber
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.union.union

@Table("sales")
data class Sale(var id: Int? = null, var name: String? = null) : KPojo

fun invalidCalls() {
    val two = Sale().select { [it.id, it.name] }
    val one = Sale().select { [it.id] }
    union(two, <!KRONOS_UNION_ARITY!>one<!>)
    union(two, <!KRONOS_UNION_TYPE!>Sale().select { [it.name, it.id] }<!>)
    Sale().select().where { <!KRONOS_AGGREGATE_POSITION!>count()<!> == 1L }
    Sale().select().groupBy { <!KRONOS_AGGREGATE_POSITION!>sum(it.id)<!> }
    Sale().select { sum(<!KRONOS_NESTED_AGGREGATE!>count()<!>).alias("total") }
    Sale().select { count(<!KRONOS_NESTED_AGGREGATE!>count()<!>).alias("total") }
    Sale().select { <!KRONOS_WINDOW_REQUIRES_OVER!>rowNumber()<!>.alias("rn") }
    Sale().select { <!KRONOS_INVALID_OVER!>abs(it.id).over { }<!>.alias("bad") }
    Sale().select { sum(<!KRONOS_NESTED_WINDOW!>rowNumber().over { }<!>).alias("bad") }
}

fun validCalls() {
    Sale().select { sum(count()).over { }.alias("total") }.groupBy { it.id }
        .having { count() == 1L }
    Sale().select { abs(sum(it.id)).alias("total") }
    Sale().select { count().alias("n") }.select { sum(it.n).alias("total") }
}
