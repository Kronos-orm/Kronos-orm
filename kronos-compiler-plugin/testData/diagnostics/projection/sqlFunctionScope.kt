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
import com.kotlinorm.functions.bundled.exts.OrderedSetFunctions.percentileCont
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.groupConcat
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.find
import com.kotlinorm.orm.select.map
import com.kotlinorm.orm.union.union
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.functions.bundled.exts.PostgresFunctions.any

@Table("sales")
data class Sale(var id: Int? = null, var name: String? = null) : KPojo

fun invalidCalls() {
    Sale().map { <!KRONOS_INVALID_MODIFIER!>count().withinGroup(it.id)<!>.alias("x") }
    Sale().map { <!KRONOS_INVALID_MODIFIER!>rowNumber().filter { it.id == 1 }.over { }<!>.alias("x") }
    Sale().map { <!KRONOS_MODIFIER_ORDER!>count().filter { it.id == 1 }.filter { it.id == 2 }<!>.alias("x") }
    Sale().map { <!KRONOS_MODIFIER_ORDER!>count().over { }.filter { it.id == 1 }<!>.alias("x") }
    Sale().map { <!KRONOS_MISSING_WITHIN!>percentileCont(0.5)<!>.alias("x") }
    Sale().map { <!KRONOS_INVALID_OVER!>groupConcat(it.name).over { }<!>.alias("x") }
    val two = Sale().map { [it.id, it.name] }
    val one = Sale().map { [it.id] }
    union(two, <!KRONOS_UNION_ARITY!>one<!>)
    union(two, <!KRONOS_UNION_TYPE!>Sale().map { [it.name, it.id] }<!>)
    Sale().map().where { <!KRONOS_AGGREGATE_POSITION!>count()<!> == 1L }
    Sale().map().find { <!KRONOS_AGGREGATE_POSITION!>count()<!> == 1L }
    Sale().map().groupBy { <!KRONOS_AGGREGATE_POSITION!>sum(it.id)<!> }
    Sale().map { sum(<!KRONOS_NESTED_AGGREGATE!>count()<!>).alias("total") }
    Sale().map { count(<!KRONOS_NESTED_AGGREGATE!>count()<!>).alias("total") }
    Sale().map { <!KRONOS_WINDOW_REQUIRES_OVER!>rowNumber()<!>.alias("rn") }
    Sale().map { <!KRONOS_INVALID_OVER!>abs(it.id).over { }<!>.alias("bad") }
    Sale().map { sum(<!KRONOS_NESTED_WINDOW!>rowNumber().over { }<!>).alias("bad") }
}

fun validCalls() {
    Sale().map { count().filter { it.id == 1 }.over { sortedBy(it.id) }.alias("n") }
    Sale().map { groupConcat(it.name).sortedBy(it.id.desc()).filter { it.id == 1 }.alias("names") }
    Sale().map { percentileCont(0.5).withinGroup(it.id).alias("median") }
    Sale().map { sum(count()).over { }.alias("total") }.groupBy { it.id }
        .having { count() == 1L }
    Sale().map { abs(sum(it.id)).alias("total") }
    Sale().map { count().alias("n") }.map { sum(it.n).alias("total") }
}

@Table("metrics")
data class Metric(
    var tiny: Byte? = null, var small: Short? = null, var quantity: Long? = null,
    var ratio: Float? = null, var score: Double? = null,
    var price: java.math.BigDecimal? = null, var total: java.math.BigInteger? = null,
    var letter: Char? = null, var enabled: Boolean? = null, var stamp: java.time.Instant? = null,
    var key: Int = 0
) : KPojo

fun unionFamilies() {
    val number = Sale().map { [it.id] }
    val text = Sale().map { [it.name] }
    val flag = Metric().map { [it.enabled] }
    val unknown = Metric().map { [it.stamp] }
    union(number, Metric().map { [it.tiny] }, Metric().map { [it.small] },
        Metric().map { [it.quantity] }, Metric().map { [it.ratio] },
        Metric().map { [it.score] }, Metric().map { [it.price] }, Metric().map { [it.total] })
    text unionAll Metric().map { [it.letter] }
    flag union flag
    com.kotlinorm.orm.union.union(number, <!KRONOS_UNION_TYPE!>text<!>)
    union(number, unknown)
    union(unknown, number)
    union(flag, <!KRONOS_UNION_TYPE!>number<!>, <!KRONOS_UNION_TYPE!>text<!>)
    union(Sale().map(), number)
    union(number, Sale().map())
}

fun groupingAtConsumption() {
    Sale().map { [<!KRONOS_UNGROUPED_COLUMN!>it.name<!>, count().alias("n")] }.build()
    Sale().map { [it.name, count().alias("n")] }.groupBy { it.name }.build()
    Sale().map { [it.name] }.groupBy { it.name }.having { <!KRONOS_UNGROUPED_COLUMN!>it.id<!> == 1 }.build()
    Sale().map { [<!KRONOS_UNGROUPED_COLUMN!>it.name<!>] }.having { count(it.id) == 1L }.build()
    Sale().map { [it.name] }.having { it.id == 1 }.build()
    Sale().map { [it.name] }.distinct().<!DEPRECATION!>orderBy<!> { <!KRONOS_DISTINCT_ORDER!>it.id<!>.desc() }.build()
    Sale().map { [it.name] }.distinct().<!DEPRECATION!>orderBy<!> { it.name }.build()
    Sale().map { [it.id] }.distinct().build()
    Sale().map { [it.name, rowNumber().over { sortedBy(it.id) }.alias("rn")] }.build()
    Metric().map { count(it.key).alias("n") }.build()
    Sale().map { <!KRONOS_NULLABLE_COUNT!>count(it.id)<!>.alias("n") }.build()
    Sale().map().where { it.id == <!KRONOS_POSTGRES_FUNCTION!>any(intArrayOf(1, 2))<!> }.build()
}

// Ordinary Kotlin functions and nested queries do not inherit the enclosing aggregate.
fun localCalls() {
    val ids = listOf(1, 2)
    Sale().map { count(ids.map { it + 1 }.count()).alias("n") }
    Sale().map { count(Sale().map { count().alias("n") }.take(1)).alias("total") }
    Sale().map { groupConcat(it.name).sortedBy(abs(it.id).desc(), it.name.asc()).alias("names") }
    Sale().map { count().filter { <!KRONOS_NESTED_AGGREGATE!>count()<!> == 1L }.alias("n") }
    Sale().map { count().over { <!DEPRECATION!>orderBy<!>(<!KRONOS_NESTED_WINDOW!>rowNumber().over { }<!>) }.alias("n") }
}
