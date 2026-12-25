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

import com.kotlinorm.annotations.ColumnType
import com.kotlinorm.annotations.NonNull
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.interfaces.KPojo
import java.time.LocalDate
import kotlin.reflect.typeOf

/** Leave the Java calls untyped so FIR sees LocalDate!, including inside List<LocalDate!>. */
class PlatformRow : KPojo {
    var day = LocalDate.ofEpochDay(0L)

    @NonNull
    @ColumnType(KColumnType.TIMESTAMP)
    var required = LocalDate.ofEpochDay(1L)

    @PrimaryKey
    var key = LocalDate.ofEpochDay(2L)

    val dates = listOf(LocalDate.ofEpochDay(3L))
    val explicit: LocalDate = LocalDate.ofEpochDay(4L)
}

/**
 * Java platform storage permits null. SQL constraints come exclusively from
 * mapping annotations, and a type annotation must override classifier inference.
 */
private fun verifyColumns(row: PlatformRow) {
    val fields = row.__columns.associateBy { it.name }
    val day = fields.getValue("day")
    check(day.type == KColumnType.DATE && day.nullable)
    // LocalDate! retains both bounds in Kotlin reflection. A static reference
    // has one nullability bit, so it records the nullable upper bound instead.
    val token = checkNotNull(day.kType)
    check(token == PlatformRow::day.returnType) { "Stored $token instead of ${PlatformRow::day.returnType}" }
    check(token.classifier == LocalDate::class && !token.isMarkedNullable)
    check(token != typeOf<LocalDate>() && token != typeOf<LocalDate?>())
    val descriptor = checkNotNull(day.typeInfo).type
    check(descriptor.key == "java.time.LocalDate" && descriptor.nullable)

    // SQL constraints leave the Kotlin storage token and descriptor unchanged.
    val required = fields.getValue("required")
    check(required.type == KColumnType.TIMESTAMP && !required.nullable)
    check(required.kType == day.kType && required.typeInfo?.type == descriptor)
    check(!fields.getValue("key").nullable)
    check(fields.getValue("dates").typeInfo?.type?.arguments?.single()?.type == descriptor)
    check(fields.getValue("explicit").typeInfo?.type?.nullable == false)
}

/** Exercise direct writes and the reified safe reader on the same platform field. */
fun box(): String {
    val row = PlatformRow()
    verifyColumns(row)
    row["day"] = null
    check(row.toDataMap()["day"] == null)
    val next = LocalDate.ofEpochDay(8L)
    row.safeFromMapData<PlatformRow>(mapOf("day" to next))
    check(row.day == next)
    return "OK"
}
