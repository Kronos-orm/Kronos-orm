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

import kotlin.jvm.JvmName

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.utils.KPojoConstructionPlan
import com.kotlinorm.utils.KTypeKey
import com.kotlinorm.utils.createKPojo
import kotlin.reflect.KType
import kotlin.reflect.typeOf

@PublishedApi
internal const val DerivedQueryAlias = "q"

@PublishedApi
internal fun <T : KPojo> T.selectWithType(
    targetType: KType,
    nullableTargetType: KType = targetType,
    fields: ToSelect<T, Any?> = null
): SelectClause<T, T, T> = SelectClause(this, fields, targetType, nullableTargetType)

inline fun <reified T : KPojo> T.select(noinline fields: ToSelect<T, Any?> = null): SelectClause<T, T, T> {
    return selectWithType(typeOf<T>(), typeOf<T?>(), fields)
}

/** Limit a generic selectable while retaining it as a composable SQL query. */
inline fun <reified S : KPojo> KSelectable<S>.take(count: Int): SelectClause<S, S, S> {
    require(count >= 0) { "take count must be non-negative" }
    return select().take(count)
}

/** Skip rows in a generic selectable while retaining the query for later composition. */
inline fun <reified S : KPojo> KSelectable<S>.skip(count: Int): SelectClause<S, S, S> {
    require(count >= 0) { "skip count must be non-negative" }
    return select().skip(count)
}

/**
 * No explicit predicate means read using the entity's populated values. Only a
 * non-null predicate can enter the separate, mutation-capable [FilteredRows] API.
 */
@Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
@kotlin.internal.LowPriorityInOverloadResolution
inline fun <reified T : KPojo> T.where(noinline selectCondition: ToFilter<T, Boolean?>? = null): FilteredQuery<T> {
    return FilteredQuery(this, typeOf<T>(), typeOf<T?>(), selectCondition)
}

/**
 * Start a derived SELECT using the preceding query's actual result type. The fresh
 * row exposes its output names and prevents the outer clause changing the inner plan.
 */
inline fun <reified S : KPojo> KSelectable<S>.select(
    noinline fields: ToSelect<S, Any?> = null
): SelectClause<S, S, S> {
    // A generated projection may differ from the original entity retained by this query.
    val source = Kronos.createKPojo(selectedType) as S
    return SelectClause(
        source,
        fields,
        selectedType,
        nullableSelectedType,
        sourceQuery = this,
        sourceAlias = DerivedQueryAlias
    )
}

/**
 * Executes this query with [predicate] and returns the first matching row, or `null`.
 * In a FIR projection the compiler can preserve the query boundary as a scalar subquery.
 */
inline fun <reified S : KPojo> KSelectable<S>.find(
    noinline predicate: ToFilter<S, Boolean?>
): S? = where(predicate).firstOrNull()

/**
 * Filters this query's selected result rows through a derived-query boundary.
 *
 * Unlike [SelectClause.where], whose receiver is the current query layer's source type,
 * this predicate receives only the [KSelectable] result type emitted by the current query.
 */
inline fun <reified Selected : KPojo> KSelectable<Selected>.where(
    noinline predicate: ToFilter<Selected, Boolean?>
): SelectClause<Selected, Selected, Selected> = select().where(predicate)

/**
 * Filter the projected row after window evaluation, e.g. ranked.qualify { it.rn == 1 }.
 * Use the same derived table as select().where so that dialects without QUALIFY
 * also bind generated aliases, parameters and result metadata in the outer query.
 */
inline fun <reified Selected : KPojo> KSelectable<Selected>.qualify(
    noinline predicate: ToFilter<Selected, Boolean?>
): SelectClause<Selected, Selected, Selected> = select().where(predicate)

/**
 * FIR supplies both the projected row and the receiver used by sorting. Reuse
 * the entity when the latter is unchanged, preserving the original table identity.
 */
@PublishedApi
internal inline fun <T : KPojo, reified R : KPojo, reified C : KPojo> T.selectGeneratedProjection(
    noinline fields: ToSelect<T, Any?> = null
): SelectClause<T, R, C> {
    val projectionType = typeOf<R>()
    @Suppress("UNCHECKED_CAST")
    // Computed aliases need an additional receiver with their generated properties.
    val contextPojo = if (this is C) {
        this as C
    } else {
        createKPojo<C>()
    }
    return SelectClause(this, fields, projectionType, typeOf<R?>(), contextPojo)
}

/**
 * The JVM plugin has already materialized the projection and context classes.
 * Only their type literals are shared. The receiver check, current factory and
 * result cast must run on every invocation, including after an override closes.
 */
@PublishedApi
internal inline fun <T : KPojo, R : KPojo, reified C : KPojo> T.selectGeneratedProjection(
    noinline fields: ToSelect<T, Any?>,
    projectionType: KType,
    nullableProjectionType: KType,
    contextType: KType
): SelectClause<T, R, C> {
    val contextPojo: C = if (this is C) this else Kronos.createKPojo(contextType) as C
    return SelectClause(this, fields, projectionType, nullableProjectionType, contextPojo)
}

/**
 * A generated sort context is mutable, so only its construction plan can be shared.
 * Keep the Kronos receiver initialization and the live factory lookup at the same
 * point as in the KType overload, before the clause snapshots the source entity.
 */
@OptIn(InternalKronosApi::class)
@PublishedApi
internal inline fun <T : KPojo, R : KPojo, reified C : KPojo> T.selectGeneratedProjection(
    noinline fields: ToSelect<T, Any?>,
    projectionType: KType,
    nullableProjectionType: KType,
    contextPlan: KPojoConstructionPlan
): SelectClause<T, R, C> {
    val contextPojo: C = if (this is C) this else Kronos.run { contextPlan.create() as C }
    return SelectClause(this, fields, projectionType, nullableProjectionType, contextPojo)
}

/** The IR emitter already owns this immutable physical column. Preserve the row factory and result type. */
@PublishedApi
internal inline fun <T : KPojo, reified R : KPojo, reified C : KPojo> T.selectGeneratedProjection(
    name: String,
    item: SqlSelectItem.Expr
): SelectClause<T, R, C> = selectGeneratedProjection<T, R, C>().apply { captureColumn(name, item) }

/**
 * Bind fields against the inner query's output. The next result and sorting context
 * are generated independently, since computed aliases can change their property types.
 */
@PublishedApi
internal inline fun <S : KPojo, reified R : KPojo, reified C : KPojo> KSelectable<S>.selectGeneratedProjection(
    noinline fields: ToSelect<S, Any?> = null
): SelectClause<S, R, C> {
    // A generated projection may differ from the original entity retained by this query.
    val source = Kronos.createKPojo(selectedType) as S
    val projectionType = typeOf<R>()
    return SelectClause(
        source,
        fields,
        projectionType,
        typeOf<R?>(),
        createKPojo<C>(),
        sourceQuery = this,
        sourceAlias = DerivedQueryAlias
    )
}

/**
 * Selects rows as [R] using a complete projection [KType].
 *
 * [projectionType] must equal `typeOf<R>()`; the nullable selected type is `typeOf<R?>()`.
 *
 * @throws IllegalArgumentException when [projectionType] does not match the reified [R]
 */
@JvmName("selectProjection")
inline fun <reified T : KPojo, reified R : KPojo> T.select(
    projectionType: KType = typeOf<R>(),
    noinline fields: ToSelect<T, Any?> = null
): SelectClause<T, R, T> {
    val validatedType = requireProjectionType(projectionType, typeOf<R>())
    return SelectClause(this, fields, validatedType, typeOf<R?>())
}

fun <T : KPojo> T.db(name: String) = this to name

inline fun <reified T : KPojo> Pair<T, String>.select(noinline fields: ToSelect<T, Any?> = null) =
    SelectClause<T, T, T>(this.first, fields, typeOf<T>(), typeOf<T?>()).db(this.second)

/**
 * Selects rows from a named database as [R] using a complete projection [KType].
 *
 * [projectionType] must equal `typeOf<R>()`; the nullable selected type is `typeOf<R?>()`.
 *
 * @throws IllegalArgumentException when [projectionType] does not match the reified [R]
 */
inline fun <T : KPojo, reified R : KPojo> Pair<T, String>.select(
    projectionType: KType = typeOf<R>(),
    noinline fields: ToSelect<T, Any?> = null
) = requireProjectionType(projectionType, typeOf<R>()).let { validatedType ->
    SelectClause<T, R, T>(this.first, fields, validatedType, typeOf<R?>()).db(this.second)
}

/**
 * Validates an explicit projection type against its reified result type.
 *
 * @return [projectionType] unchanged when both complete KTypes match
 * @throws IllegalArgumentException when the types differ
 */
@PublishedApi
internal fun requireProjectionType(projectionType: KType, reifiedType: KType): KType {
    require(sameProjectionType(projectionType, reifiedType)) {
        "Projection type $projectionType does not match reified result type $reifiedType"
    }
    return projectionType
}

@PublishedApi
internal fun sameProjectionType(
    first: KType,
    second: KType
): Boolean = KTypeKey.from(first) == KTypeKey.from(second)
