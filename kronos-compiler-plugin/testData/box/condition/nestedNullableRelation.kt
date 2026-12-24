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

// Verifies that a two-hop relation uses declared metadata even when the first relation is absent.

import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery

@Table("nested_city")
data class NestedCity(@Column("city_key") val id: Int? = null) : KPojo

@Table("nested_address")
data class NestedAddress(
    val id: Int? = null,
    val cityId: Int? = null,
    @Cascade(["cityId"], ["id"]) val city: NestedCity? = null
) : KPojo

@Table("nested_user")
data class NestedUser(
    val id: Int? = null,
    val addressId: Int? = null,
    @Cascade(["addressId"], ["id"]) val address: NestedAddress? = null
) : KPojo

fun box(): String {
    val query = NestedUser().select { it.id }.where {
        it.id == it.address?.city?.id
    }.toSqlQuery() as SqlQuery.Select
    val comparison = query.where as? SqlExpr.Binary ?: return "Fail: missing comparison in $query"
    val column = comparison.right as? SqlExpr.Column ?: return "Fail: target was ${comparison.right}"
    if (column.columnName != "city_key") return "Fail: related column was $column"
    return "OK"
}
