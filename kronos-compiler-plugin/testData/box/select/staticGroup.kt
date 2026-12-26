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

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.statement.SqlQuery

@Table("group_sale")
data class GroupSale(@Column("sales_region") var region: Int = 0, var id: Int = 0) : KPojo

data class GroupCard(val region: Int)

private fun scalar(row: GroupSale) =
    row.select { it.region }.groupBy { it.region }.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select

private fun dto(row: GroupSale) =
    row.select { GroupCard(it.region) }.groupBy { it.region }.toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select

private fun SqlGroup.keys() = items.map { (it as SqlGroupingItem.Expr).item as SqlExpr.Column }

private fun staticGroups(): List<SqlGroup> {
    val holder = Class.forName("\$KronosSql\$GroupSale", true, GroupSale::class.java.classLoader)
    return holder.declaredFields.filter { it.type == SqlGroup::class.java }.map {
        it.isAccessible = true
        it.get(null) as SqlGroup
    }
}

/**
 * Scalar and constructor projections must both lower their own single-key group. A live
 * field rename must rebind that invocation while leaving the two static trees unchanged.
 */
private fun verifyStaticGroups(row: GroupSale) {
    val groups = staticGroups()
    check(groups.size == 2)
    val keys = groups.map { it.keys().single() }
    check(keys.all { it.tableName == null && it.columnName == "sales_region" })
    val scalarKey = scalar(row).groupBy!!.keys().single()
    val dtoKey = dto(row).groupBy!!.keys().single()
    check(keys.any { it === scalarKey } && keys.any { it === dtoKey })

    val field = row.__columns.first { it.name == "region" }
    val original = field.columnName
    try {
        field.columnName = "custom_region"
        check(scalar(row).groupBy!!.keys().single().columnName == "custom_region")
        check(dto(row).groupBy!!.keys().single().columnName == "custom_region")
        check(groups.all { it.keys().single().columnName == "sales_region" })
    } finally {
        field.columnName = original
    }
    check(scalar(row).groupBy!!.keys().single().columnName == "sales_region")
}

fun box(): String {
    val row = GroupSale()
    verifyStaticGroups(row)
    val mixed = row.select { it.region }.groupBy { [it.region, it.id, it.region] }
        .toSqlQuery(CompilerTestDataSourceWrapper) as SqlQuery.Select
    check(mixed.groupBy!!.keys().map { it.columnName } == listOf("sales_region", "id", "sales_region"))
    return "OK"
}
