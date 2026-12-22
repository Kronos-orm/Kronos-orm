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

package com.kotlinorm.utils

import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.dsl.Field
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A private object generated inside each eligible entity holds one template.
 * Its fixed column and table names are final. Names inherited from the global
 * configuration are stored in their original Kotlin spelling until construction.
 *
 * This class is public so generated code in another module can construct it.
 * Never return a seed, even for a read-only operation: every Field has setters.
 * Cascades contain mutable arrays, so their owners use ordinary field generation.
 */
class GeneratedColumnTemplate(
    fields: List<Field>,
    inheritedColumns: Array<out String>,
    private val inheritedTable: Boolean,
) {
    private val seeds = inheritedColumns.toHashSet().let { inherited ->
        fields.map { field ->
            require(field.cascade == null) { "Cascade fields require instance-owned metadata." }
            ColumnSeed(field.copy(), field.name in inherited)
        }
    }
    private val inheritsColumns = inheritedColumns.isNotEmpty()
    internal val size: Int get() = seeds.size

    /**
     * Capture built-in strategies before the entity escapes. Custom strategies
     * can throw or even replace either strategy during a callback. In that case
     * evaluate every dynamic name immediately, in constructor argument order.
     */
    fun newColumns(): MutableList<Field> {
        val columns = if (inheritsColumns) Kronos.fieldNamingStrategy else Naming.NONE
        val table = if (inheritedTable) Kronos.tableNamingStrategy else Naming.NONE
        return if (columns is Naming && table is Naming) {
            DeferredColumns(this, columns, table)
        } else {
            materialize(null, null)
        }
    }

    /**
     * Copy every seed exactly once per published list. Null strategies select the
     * eager custom path for both names, since one callback can replace the other.
     * Field.copy retains annotations, KTypes, primary keys and immutable descriptors.
     */
    internal fun materialize(columns: Naming?, table: Naming?): ArrayList<Field> {
        val result = ArrayList<Field>(seeds.size)
        for (seed in seeds) {
            // A stateful field callback must run before this column's table callback.
            val columnName = seed.columnName(columns)
            val tableName = when {
                !inheritedTable -> seed.field.tableName
                table == null -> Kronos.tableNamingStrategy.k2db(seed.field.tableName)
                table == Naming.LINE_HUMP -> snakeTable
                else -> seed.field.tableName
            }
            result.add(seed.field.copy(columnName = columnName, tableName = tableName))
        }
        return result
    }

    // An inherited table has the same raw name for every field in the model.
    private val snakeTable = if (inheritedTable && seeds.isNotEmpty()) Naming.LINE_HUMP.k2db(seeds.first().field.tableName) else ""

    private class ColumnSeed(val field: Field, val inherited: Boolean) {
        private val snakeName = if (inherited) Naming.LINE_HUMP.k2db(field.name) else field.columnName

        /** Literal names bypass both global strategies, even when the spelling matches the Kotlin property. */
        fun columnName(strategy: Naming?): String = when {
            !inherited -> field.columnName
            strategy == null -> Kronos.fieldNamingStrategy.k2db(field.name)
            strategy == Naming.LINE_HUMP -> snakeName
            else -> field.name
        }
    }
}

/**
 * A fresh per-instance list. The holder never exposes prototype fields to
 * iterators, sublists, equality checks or callers reading the same row concurrently.
 * Delegate to one real ArrayList so views and iterators share its mutation history.
 * Concurrent structural writes require the same external synchronization as ArrayList.
 */
@OptIn(ExperimentalAtomicApi::class)
private class DeferredColumns(
    private val template: GeneratedColumnTemplate,
    private val columns: Naming,
    private val table: Naming,
) : MutableList<Field>, RandomAccess {
    private val published = AtomicReference<ArrayList<Field>?>(null)

    /** Only built-ins reach this point, so a losing CAS cannot duplicate user callbacks. */
    private fun storage(): ArrayList<Field> {
        published.load()?.let { return it }
        val candidate = template.materialize(columns, table)
        return if (published.compareAndSet(null, candidate)) candidate else checkNotNull(published.load())
    }

    override val size: Int get() = published.load()?.size ?: template.size
    override fun isEmpty(): Boolean = size == 0
    override fun get(index: Int): Field = storage()[index]
    override fun set(index: Int, element: Field): Field = storage().set(index, element)
    override fun add(element: Field): Boolean = storage().add(element)
    override fun add(index: Int, element: Field) = storage().add(index, element)
    override fun addAll(elements: Collection<Field>): Boolean = storage().addAll(elements)
    override fun addAll(index: Int, elements: Collection<Field>): Boolean = storage().addAll(index, elements)
    override fun remove(element: Field): Boolean = storage().remove(element)
    override fun removeAt(index: Int): Field = storage().removeAt(index)
    override fun removeAll(elements: Collection<Field>): Boolean = storage().removeAll(elements)
    override fun retainAll(elements: Collection<Field>): Boolean = storage().retainAll(elements)
    override fun clear() = storage().clear()
    override fun contains(element: Field): Boolean = storage().contains(element)
    override fun containsAll(elements: Collection<Field>): Boolean = storage().containsAll(elements)
    override fun indexOf(element: Field): Int = storage().indexOf(element)
    override fun lastIndexOf(element: Field): Int = storage().lastIndexOf(element)
    override fun iterator(): MutableIterator<Field> = storage().iterator()
    override fun listIterator(): MutableListIterator<Field> = storage().listIterator()
    override fun listIterator(index: Int): MutableListIterator<Field> = storage().listIterator(index)
    override fun subList(fromIndex: Int, toIndex: Int): MutableList<Field> = storage().subList(fromIndex, toIndex)
    override fun equals(other: Any?): Boolean = this === other || storage() == other
    override fun hashCode(): Int = storage().hashCode()
    override fun toString(): String = storage().toString()
}
