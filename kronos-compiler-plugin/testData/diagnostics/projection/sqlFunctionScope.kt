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
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.union.union
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.functions.bundled.exts.PostgresFunctions.any

@Table("sales")
data class Sale(var id: Int? = null, var name: String? = null) : KPojo

fun invalidCalls() {
    Sale().select { <!KRONOS_INVALID_MODIFIER!>count().withinGroup(it.id)<!>.alias("x") }
    Sale().select { <!KRONOS_INVALID_MODIFIER!>rowNumber().filter { it.id == 1 }.over { }<!>.alias("x") }
    Sale().select { <!KRONOS_MODIFIER_ORDER!>count().filter { it.id == 1 }.filter { it.id == 2 }<!>.alias("x") }
    Sale().select { <!KRONOS_MODIFIER_ORDER!>count().over { }.filter { it.id == 1 }<!>.alias("x") }
    Sale().select { <!KRONOS_MISSING_WITHIN!>percentileCont(0.5)<!>.alias("x") }
    Sale().select { <!KRONOS_INVALID_OVER!>groupConcat(it.name).over { }<!>.alias("x") }
    val two = Sale().select { [it.id, it.name] }
    val one = Sale().select { [it.id] }
    union(two, <!KRONOS_UNION_ARITY!>one<!>)
    union(two, <!KRONOS_UNION_TYPE!>Sale().select { [it.name, it.id] }<!>)
    Sale().select().where { <!KRONOS_AGGREGATE_POSITION!>count()<!> == 1L }
    Sale().select().find { <!KRONOS_AGGREGATE_POSITION!>count()<!> == 1L }
    Sale().select().groupBy { <!KRONOS_AGGREGATE_POSITION!>sum(it.id)<!> }
    Sale().select { sum(<!KRONOS_NESTED_AGGREGATE!>count()<!>).alias("total") }
    Sale().select { count(<!KRONOS_NESTED_AGGREGATE!>count()<!>).alias("total") }
    Sale().select { <!KRONOS_WINDOW_REQUIRES_OVER!>rowNumber()<!>.alias("rn") }
    Sale().select { <!KRONOS_INVALID_OVER!>abs(it.id).over { }<!>.alias("bad") }
    Sale().select { sum(<!KRONOS_NESTED_WINDOW!>rowNumber().over { }<!>).alias("bad") }
}

fun validCalls() {
    Sale().select { count().filter { it.id == 1 }.over { orderBy(it.id) }.alias("n") }
    Sale().select { groupConcat(it.name).orderBy(it.id.desc()).filter { it.id == 1 }.alias("names") }
    Sale().select { percentileCont(0.5).withinGroup(it.id).alias("median") }
    Sale().select { sum(count()).over { }.alias("total") }.groupBy { it.id }
        .having { count() == 1L }
    Sale().select { abs(sum(it.id)).alias("total") }
    Sale().select { count().alias("n") }.select { sum(it.n).alias("total") }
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
    val number = Sale().select { [it.id] }
    val text = Sale().select { [it.name] }
    val flag = Metric().select { [it.enabled] }
    val unknown = Metric().select { [it.stamp] }
    union(number, Metric().select { [it.tiny] }, Metric().select { [it.small] },
        Metric().select { [it.quantity] }, Metric().select { [it.ratio] },
        Metric().select { [it.score] }, Metric().select { [it.price] }, Metric().select { [it.total] })
    text unionAll Metric().select { [it.letter] }
    flag union flag
    com.kotlinorm.orm.union.union(number, <!KRONOS_UNION_TYPE!>text<!>)
    union(number, unknown)
    union(unknown, number)
    union(flag, <!KRONOS_UNION_TYPE!>number<!>, <!KRONOS_UNION_TYPE!>text<!>)
    union(Sale().select(), number)
    union(number, Sale().select())
}

fun groupingAtConsumption() {
    Sale().select { [<!KRONOS_UNGROUPED_COLUMN!>it.name<!>, count().alias("n")] }.build()
    Sale().select { [it.name, count().alias("n")] }.groupBy { it.name }.build()
    Sale().select { [it.name] }.groupBy { it.name }.having { <!KRONOS_UNGROUPED_COLUMN!>it.id<!> == 1 }.build()
    Sale().select { [<!KRONOS_UNGROUPED_COLUMN!>it.name<!>] }.having { count(it.id) == 1L }.build()
    Sale().select { [it.name] }.having { it.id == 1 }.build()
    Sale().select { [it.name] }.distinct().orderBy { <!KRONOS_DISTINCT_ORDER!>it.id<!>.desc() }.build()
    Sale().select { [it.name] }.distinct().orderBy { it.name }.build()
    Sale().select { [it.id] }.distinct().build()
    Sale().select { [it.name, rowNumber().over { orderBy(it.id) }.alias("rn")] }.build()
    Metric().select { count(it.key).alias("n") }.build()
    Sale().select { <!KRONOS_NULLABLE_COUNT!>count(it.id)<!>.alias("n") }.build()
    Sale().select().where { it.id == <!KRONOS_POSTGRES_FUNCTION!>any(intArrayOf(1, 2))<!> }.build()
}

// Ordinary Kotlin functions and nested queries do not inherit the enclosing aggregate.
fun localCalls() {
    val ids = listOf(1, 2)
    Sale().select { count(ids.map { it + 1 }.count()).alias("n") }
    Sale().select { count(Sale().select { count().alias("n") }.take(1)).alias("total") }
    Sale().select { groupConcat(it.name).orderBy(abs(it.id).desc(), it.name.asc()).alias("names") }
    Sale().select { count().filter { <!KRONOS_NESTED_AGGREGATE!>count()<!> == 1L }.alias("n") }
    Sale().select { count().over { orderBy(<!KRONOS_NESTED_WINDOW!>rowNumber().over { }<!>) }.alias("n") }
}

// The terminal must see each SELECT, WHERE and ORDER BY callback before IR specialization.
fun directClauseDiagnostics(low: Int, high: Int) {
    Metric().select { <!KRONOS_UNGROUPED_COLUMN!>it.tiny<!> }.groupBy { it.key }.build()
    Metric().select { it.tiny }.where { it.key >= low && it.key < high }
        .orderByDesc { <!KRONOS_DISTINCT_ORDER!>it.key<!> }.distinct().build()
    Metric().select { [<!KRONOS_UNGROUPED_COLUMN!>it.tiny<!>, count().alias("n")] }
        .where { it.key == low }.orderBy { it.key }.build()
    Metric().select { [<!KRONOS_UNGROUPED_COLUMN!>it.tiny<!>] }
        .where { it.key > low }.groupBy { it.key }.build()
    Metric().select { it.key }.where { it.key >= low && it.key < high }
        .distinct().orderBy { it.key }.build()
    Metric().select { [it.key, rowNumber().over { orderBy(it.key) }.alias("rn")] }
        .where { it.key == low }.orderBy { it.key }.build()
}
