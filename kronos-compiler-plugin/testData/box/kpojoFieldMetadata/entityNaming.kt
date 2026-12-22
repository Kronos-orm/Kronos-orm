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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.Version
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosNamingStrategy
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.map
import com.kotlinorm.utils.initializeKronosMetadata
import kotlin.reflect.typeOf

@Table(naming = NamingStrategy.NONE)
open class OriginalFields {
    @Version var rowVersion: Int = 1
    @Column("legacy_key") var userKey: Long = 0
}

@Table(naming = NamingStrategy.LINE_HUMP)
class UserURLLog(var userName: String = "") : OriginalFields(), KPojo

@Table(naming = NamingStrategy.NONE)
class ExactName(var rawValue: String = "") : KPojo

object TenantNaming : KronosNamingStrategy {
    var prefix = "tenant_"
    override fun k2db(name: String) = prefix + name
    override fun db2k(name: String) = name.removePrefix(prefix)
}

@Table(namingWith = TenantNaming::class)
class CustomRow(var userName: String = "") : KPojo

@Table("pinned", namingWith = TenantNaming::class)
class PinnedRow(@Column("stored") var userName: String = "", var otherName: String = "") : KPojo

@Table(naming = NamingStrategy.LINE_HUMP)
class MixedRow(
    @Column("raw_KEY", namingWith = TenantNaming::class) var rawKey: Long = 0,
    @Column(naming = NamingStrategy.NONE) var userName: String = "",
    @Column(namingWith = TenantNaming::class) var tenantId: Long = 0,
    @Column var otherValue: Int = 0,
) : KPojo

@Table("users", namingWith = TenantNaming::class)
class FixedColumn(
    @Column(naming = NamingStrategy.LINE_HUMP) var accountId: Long = 0
) : KPojo

@Table
class DynamicRow(var rawValue: String = "") : KPojo

/** Both the strategy field and its column use the concrete entity's convention, even on inherited properties. */
private fun checkInheritedFields() {
    val row = UserURLLog()
    check(row.__tableName == "user_u_r_l_log")
    check(row.__columns.all { it.tableName == row.__tableName })
    check(row.__columns.associate { it.name to it.columnName } == mapOf(
        "userName" to "user_name", "rowVersion" to "row_version", "userKey" to "legacy_key"
    ))
    check(row.__optimisticLock.field.columnName == "row_version")
}

/** Request the actual generated projection class without connecting to a database. */
private inline fun <reified T : KPojo> SelectClause<*, T, *>.projectionRow(): KPojo =
    Kronos.createKPojo(typeOf<T>())

/**
 * Materialization still needs the source's table convention. Output labels are
 * already fixed by the SQL planner and must survive a second naming pass unchanged.
 */
private fun checkProjectionLabels() {
    val fixed = UserURLLog().map { [it.userName.alias("displayName")] }.projectionRow()
    val custom = CustomRow().map { [it.userName.alias("displayName")] }.projectionRow()
    check(fixed.__tableName == "user_u_r_l_log")
    check(custom.__tableName == "tenant_CustomRow")
    for (row in listOf(fixed, custom)) {
        val field = row.__columns.single()
        check(field.tableName == row.__tableName)
        check(field.columnName == "displayName")
    }
}

/**
 * Each property makes its own choice. A literal skips even a custom object on
 * the same property. A bare Column inherits the table rule, while NONE pins the
 * Kotlin spelling. The reverse override also works on a custom-named entity.
 */
private fun checkColumnOverrides() {
    val mixed = MixedRow()
    check(mixed.__tableName == "mixed_row")
    check(mixed.__columns.map { it.columnName } == listOf(
        "raw_KEY", "userName", "tenant_tenantId", "other_value"
    ))
    val fixed = FixedColumn()
    check(fixed.__tableName == "users")
    check(fixed.__columns.single().columnName == "account_id")
}

/** Changing the singleton affects new instances only. Explicit names bypass the custom object. */
private fun checkCustomStrategy() {
    val pinned = PinnedRow()
    check(pinned.__tableName == "pinned")
    check(pinned.__columns.map { it.columnName } == listOf("stored", "tenant_otherName"))
    val first = CustomRow()
    TenantNaming.prefix = "next_"
    check(CustomRow().__tableName == "next_CustomRow")
    check(first.__tableName == "tenant_CustomRow")
    check(first.__columns.single().columnName == "tenant_userName")
}

/**
 * Give globals different conventions so swapping table and field accessors is observable.
 * Restore both settings even if a generated projection or entity fails construction.
 */
fun box(): String {
    val table = Kronos.tableNamingStrategy
    val field = Kronos.fieldNamingStrategy
    try {
        Kronos.tableNamingStrategy = TenantNaming
        Kronos.fieldNamingStrategy = NamingStrategy.LINE_HUMP
        initializeKronosMetadata()
        val initial = DynamicRow()
        check(initial.__tableName == "tenant_DynamicRow")
        check(initial.__columns.single().columnName == "raw_value")
        check(ExactName().__tableName == "ExactName")
        check(ExactName().__columns.single().columnName == "rawValue")
        // Every entity rule below differs from both global defaults.
        Kronos.tableNamingStrategy = NamingStrategy.NONE
        Kronos.fieldNamingStrategy = NamingStrategy.NONE
        val current = DynamicRow()
        check(current.__tableName == "DynamicRow")
        check(current.__columns.single().columnName == "rawValue")
        check(initial.__tableName == "tenant_DynamicRow")
        check(initial.__columns.single().columnName == "raw_value")
        checkInheritedFields()
        checkProjectionLabels()
        checkColumnOverrides()
        checkCustomStrategy()
        return "OK"
    } finally {
        TenantNaming.prefix = "tenant_"
        Kronos.tableNamingStrategy = table
        Kronos.fieldNamingStrategy = field
    }
}
