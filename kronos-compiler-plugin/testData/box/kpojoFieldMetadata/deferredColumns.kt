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

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.ColumnType
import com.kotlinorm.annotations.Default
import com.kotlinorm.annotations.Ignore
import com.kotlinorm.annotations.NonNull
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.IgnoreAction
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.NamingStrategy
import kotlin.reflect.typeOf

class DeferredRow(
    @PrimaryKey(identity = true) var userId: Long? = null,
    @Column("explicitName") @Default("guest") @NonNull var explicitName: String = "",
    @Column(naming = Naming.NONE) @Ignore([IgnoreAction.SELECT]) var privateName: String = "",
    @Column(naming = Naming.LINE_HUMP) @ColumnType(KColumnType.DECIMAL, 12, 3) var lineValue: Double = 0.0,
    var otherValue: Int = 0,
) : KPojo

/**
 * Both rows use the same private template, including the first row whose
 * fields have not been inspected when the two global strategies change.
 */
private fun verifySnapshots() {
    Kronos.tableNamingStrategy = Naming.NONE
    Kronos.fieldNamingStrategy = Naming.LINE_HUMP
    val first = DeferredRow()
    Kronos.tableNamingStrategy = Naming.LINE_HUMP
    Kronos.fieldNamingStrategy = Naming.NONE
    val second = DeferredRow()

    // Explicit spelling and per-column conventions take precedence over either snapshot.
    val columns = first.__columns
    check(columns.map { it.columnName } == listOf("user_id", "explicitName", "privateName", "line_value", "other_value"))
    check(columns.all { it.tableName == "DeferredRow" })
    check(second.__columns.all { it.tableName == "deferred_row" })
    check(second.__columns.map { it.columnName } == listOf("userId", "explicitName", "privateName", "line_value", "otherValue"))
    verifyMetadata(columns)
    columns.first().primaryKey = PrimaryKeyType.NOT
    verifyMetadata(second.__columns)
    val replacement = mutableListOf<Field>()
    first.__columns = replacement
    check(first.__columns === replacement)
}

/** SQL dimensions, defaults and key constraints must survive the copy. */
private fun verifyMetadata(columns: List<Field>) {
    check(columns[0].kType == typeOf<Long?>())
    check(columns[0].primaryKey == PrimaryKeyType.IDENTITY && !columns[0].nullable)
    check(columns[1].defaultValue == "guest" && !columns[1].nullable)
    check(IgnoreAction.SELECT in columns[2].ignoreRules)
    check(columns[3].type == KColumnType.DECIMAL)
    check(columns[3].length == 12 && columns[3].scale == 3)
}

/**
 * The first callback installs a new strategy. The last implicit column must
 * observe the replacement immediately, with no calls on later field reads.
 */
private fun verifyCustomNames() {
    val calls = mutableListOf<String>()
    Kronos.fieldNamingStrategy = object : NamingStrategy {
        override fun db2k(name: String) = name
        override fun k2db(name: String): String {
            calls += name
            Kronos.fieldNamingStrategy = Naming.LINE_HUMP
            return "custom_" + name
        }
    }
    val row = DeferredRow()
    check(calls == listOf("userId"))
    Kronos.fieldNamingStrategy = Naming.NONE
    check(row.__columns.first().columnName == "custom_userId")
    check(row.__columns.last().columnName == "other_value")
    check(calls.size == 1)
}

/** Restore the globals even if a check fails, keeping the other compiler fixtures independent. */
fun box(): String {
    val table = Kronos.tableNamingStrategy
    val field = Kronos.fieldNamingStrategy
    try {
        verifySnapshots()
        verifyCustomNames()
        return "OK"
    } finally {
        Kronos.tableNamingStrategy = table
        Kronos.fieldNamingStrategy = field
    }
}
