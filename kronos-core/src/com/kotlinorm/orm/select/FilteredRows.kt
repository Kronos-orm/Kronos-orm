/**
 * Copyright 2022-2025 kronos-orm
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

package com.kotlinorm.orm.select

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.delete.DeleteClause
import com.kotlinorm.orm.update.UpdateClause
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.beans.dsl.KTableForSet
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** Keep the predicate until the operation is known so each clause binds its own parameters. */
class FilteredRows<T : KPojo> @PublishedApi internal constructor(
    @PublishedApi internal val source: T,
    private val rowType: KType,
    private val nullableRowType: KType,
    @PublishedApi internal val predicate: ToFilter<T, Boolean?>
) {
    fun update(assignments: KTableForSet<T>.(T) -> Unit): UpdateClause<T> {
        val clause = UpdateClause(source, rowType, null).where(predicate)
        requireNotNull(clause.context.where) { "UPDATE requires a filter predicate" }
        clause.set(assignments)
        // An empty SET otherwise means "write all entity columns" to UpdatePlanner.
        require(clause.context.setPairs.isNotEmpty()) { "Filtered UPDATE requires at least one assignment" }
        return clause
    }

    fun delete(): DeleteClause<T> {
        val clause = DeleteClause(source, rowType).where(predicate)
        requireNotNull(clause.context.where) { "DELETE requires a filter predicate" }
        return clause
    }

    fun toList(wrapper: com.kotlinorm.interfaces.KronosDataSourceWrapper? = null): List<T> =
        source.selectWithType(rowType, nullableRowType).where(predicate).toList(wrapper)
}

inline fun <reified T : KPojo> T.filter(noinline predicate: ToFilter<T, Boolean?>): FilteredRows<T> =
    FilteredRows(this, typeOf<T>(), typeOf<T?>(), predicate)

inline fun <reified T : KPojo> FilteredRows<T>.map(
    noinline fields: ToSelect<T, Any?>
): SelectClause<T, T, T> = source.map(fields).where(predicate)

@PublishedApi
internal inline fun <reified T : KPojo, reified R : KPojo, reified C : KPojo> FilteredRows<T>.selectGeneratedProjection(
    noinline fields: ToSelect<T, Any?>
): SelectClause<T, R, C> = source.selectGeneratedProjection<T, R, C>(fields).where(predicate)
