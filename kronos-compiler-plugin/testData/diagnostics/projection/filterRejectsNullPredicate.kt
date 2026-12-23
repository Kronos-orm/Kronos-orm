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

// Verifies the derived-query where contract rejects a null predicate.

import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where

@Table("tb_filter_rejects_null")
data class FilterRejectsNullUser(
    var id: Int? = null,
) : KPojo

fun invalidNullFilterPredicate() {
    val query: KSelectable<FilterRejectsNullUser> = FilterRejectsNullUser().select()
    query.where(<!NULL_FOR_NONNULL_TYPE!>null<!>)
}
