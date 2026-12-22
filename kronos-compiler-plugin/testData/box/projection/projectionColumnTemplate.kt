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
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.NamingStrategy
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.map
import com.kotlinorm.utils.GeneratedColumnTemplate
import com.kotlinorm.utils.initializeKronosMetadata
import kotlin.reflect.KType
import kotlin.reflect.typeOf

class ProjectedItem(
    var id: Long? = null,
    @Serialize var payload: String? = null,
    var unselected: String? = null
) : KPojo

private inline fun <reified R : KPojo, reified C : KPojo> SelectClause<*, R, C>.rowTypes() =
    typeOf<R>() to typeOf<C>()

private class CountingNames : NamingStrategy {
    var calls = 0
    override fun k2db(name: String) = "table${++calls}_$name"
    override fun db2k(name: String) = name.substringAfter('_')
}

/**
 * Changing the strategy before the first column access must not change the
 * constructor snapshot. The SQL alias is already final even under snake case.
 */
private fun checkRows(type: KType, context: Boolean) {
    Kronos.tableNamingStrategy = Naming.NONE
    val first = Kronos.createKPojo(type)
    check(first.javaClass.declaredFields.count { it.type == GeneratedColumnTemplate::class.java } == 1)
    Kronos.tableNamingStrategy = Naming.LINE_HUMP
    val next = Kronos.createKPojo(type)
    check(first.__columns.all { it.tableName == "ProjectedItem" })
    check(next.__columns.all { it.tableName == "projected_item" })
    check(next.__columns.any { it.name == "unselected" } == context)
    check(next.__columns.single { it.name == "payload" }.serializable)

    // Neither an individual field nor a structural mutation can reach the seeds.
    val alias = first.__columns.single { it.name == "itemKey" }
    alias.columnName = "changed"
    first.__columns.clear()
    val other = next.__columns.single { it.name == "itemKey" }
    check(other.columnName == "itemKey" && other !== alias)
    check(other.kType == typeOf<Long?>())
    check(Kronos.createKPojo(type).__columns.any { it.columnName == "itemKey" })
}

/** Custom callbacks must all run before the constructor returns, once per column plus the table. */
private fun checkCustomTable(type: KType, fields: Int) {
    val strategy = CountingNames()
    Kronos.tableNamingStrategy = strategy
    val row = Kronos.createKPojo(type)
    check(strategy.calls == fields + 1)
    Kronos.tableNamingStrategy = Naming.NONE
    val names = row.__columns.map { it.tableName } + row.__tableName
    check(names.toSet() == (1..(fields + 1)).map { "table${it}_ProjectedItem" }.toSet())
}

/**
 * Exercise result and context factories independently. Both must produce the
 * same aliases while only the context retains all the original source fields.
 */
fun box(): String {
    val table = Kronos.tableNamingStrategy
    val field = Kronos.fieldNamingStrategy
    try {
        initializeKronosMetadata()
        Kronos.fieldNamingStrategy = Naming.LINE_HUMP
        val query = ProjectedItem().map { [it.id.alias("itemKey"), it.payload] }
        val (result, context) = query.rowTypes()
        checkRows(result, context = false)
        checkRows(context, context = true)
        checkCustomTable(result, 2)
        checkCustomTable(context, 4)
        return "OK"
    } finally {
        Kronos.tableNamingStrategy = table
        Kronos.fieldNamingStrategy = field
    }
}
