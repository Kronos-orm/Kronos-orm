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
import com.kotlinorm.beans.dsl.KCascade
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls
import kotlin.reflect.KType

/**
 * A private object generated inside each eligible entity holds one template.
 * Its fixed column and table names are final. Names inherited from the global
 * configuration are stored in their original Kotlin spelling until construction.
 *
 * This class is public so generated code in another module can construct it.
 * Never return a seed, even for a read-only operation: every Field has setters.
 * Cascade policies are copied both on entry and when the instance first reads
 * its field. No array belonging to the template escapes into the entity.
 */
class GeneratedColumnTemplate(
    fields: List<Field>,
    inheritedColumns: Array<out String>,
    private val inheritedTable: Boolean,
) {
    private val seeds = inheritedColumns.toHashSet().let { inherited ->
        var nextRelation = 0
        fields.map { field ->
            // FIR emits the same order for the instance's relationship type arguments.
            val index = if (field.isColumn) -1 else nextRelation++
            ColumnSeed(field.copy(cascade = field.cascade?.detached()), field.name in inherited, index)
        }
    }
    private val relationCount = seeds.count { it.relationIndex >= 0 }
    private val inheritsColumns = inheritedColumns.isNotEmpty()
    internal val size: Int get() = seeds.size

    /** Scalar entities and projection classes have no instance-local relationship types. */
    fun newColumns(): MutableList<Field> = columnsForRow(null)

    /**
     * Keep reflective arguments such as List<Child?> on the entity. A JVM KType
     * may expose mutable argument storage, even when its descriptor is immutable.
     * The vararg is constructed by the generated caller and belongs to this row.
     */
    fun newColumnsWithRelations(vararg relationTypes: KType): MutableList<Field> {
        require(relationTypes.size == relationCount) { "Expected $relationCount relationship types" }
        return columnsForRow(relationTypes)
    }

    /**
     * Capture built-in strategies before the entity escapes. Custom strategies
     * can throw or even replace either strategy during a callback. In that case
     * evaluate every dynamic name immediately, in constructor argument order.
     */
    private fun columnsForRow(relationTypes: Array<out KType>?): MutableList<Field> {
        val columns = if (inheritsColumns) Kronos.fieldNamingStrategy else Naming.NONE
        val table = if (inheritedTable) Kronos.tableNamingStrategy else Naming.NONE
        return if (columns is Naming && table is Naming) {
            DeferredColumns(this, columns, table, relationTypes)
        } else {
            materialize(null, null, relationTypes)
        }
    }

    /**
     * Copy every seed exactly once per published list. Null strategies select the
     * eager custom path for both names, since one callback can replace the other.
     * Field.copy retains annotations, KTypes, primary keys and immutable descriptors.
     */
    internal fun materialize(columns: Naming?, table: Naming?, relationTypes: Array<out KType>?): ArrayList<Field> {
        val result = ArrayList<Field>(seeds.size)
        for (index in seeds.indices) result.add(copyColumn(index, columns, table, relationTypes))
        return result
    }

    /** Look up the original name without publishing any shared Field to the caller. */
    internal fun propertyName(index: Int): String = seeds[index].field.name

    /**
     * Materialize just the selected column. A stateful field callback must run
     * before this column's table callback, even when a callback changes globals.
     */
    internal fun copyColumn(
        index: Int,
        columns: Naming?,
        table: Naming?,
        relationTypes: Array<out KType>?
    ): Field {
        val seed = seeds[index]
        val columnName = seed.columnName(columns)
        val tableName = when {
            !inheritedTable -> seed.field.tableName
            table == null -> Kronos.tableNamingStrategy.k2db(seed.field.tableName)
            table == Naming.LINE_HUMP -> snakeTable
            else -> seed.field.tableName
        }
        // Never retain a mutable policy or a parameterized relation type from another row.
        val type = if (seed.relationIndex >= 0 && relationTypes != null) {
            relationTypes[seed.relationIndex]
        } else {
            seed.field.kType
        }
        return seed.field.copy(
            columnName = columnName,
            tableName = tableName,
            cascade = seed.field.cascade?.detached(),
            kType = type
        )
    }

    // An inherited table has the same raw name for every field in the model.
    private val snakeTable = if (inheritedTable && seeds.isNotEmpty()) Naming.LINE_HUMP.k2db(seeds.first().field.tableName) else ""

    private class ColumnSeed(val field: Field, val inherited: Boolean, val relationIndex: Int) {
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

/** The enum and strings are immutable. Each of the four arrays is independently writable. */
private fun KCascade.detached(): KCascade = KCascade(
    properties.copyOf(), targetProperties.copyOf(), onDelete, defaultValue.copyOf(), usage.copyOf()
)

/**
 * Compiled DSL expressions resolve a single property. Application-owned lists
 * keep ordinary first-match iteration, including any custom iterator behavior.
 */
internal fun List<Field>.firstColumnNamed(name: String): Field =
    if (this is DeferredColumns) firstNamed(name) else first { it.name == name }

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
    private val relationTypes: Array<out KType>?,
) : MutableList<Field>, RandomAccess {
    private sealed interface State
    private class Complete(val fields: ArrayList<Field>) : State

    /**
     * Allocate slots only when an expression requests a particular column.
     * Each slot is published at most once. A reader building a complete list
     * and a reader requesting one column must agree on the same Field identity.
     */
    private class Partial(size: Int) : State {
        val fields = atomicArrayOfNulls<Field>(size)
    }

    private val published = AtomicReference<State?>(null)

    /** A full-list read can skip allocating slots altogether. Never downgrade a completed list. */
    private fun readState(): State {
        published.load()?.let { return it }
        val candidate = Partial(template.size)
        return if (published.compareAndSet(null, candidate)) candidate else checkNotNull(published.load())
    }

    /** Only built-in strategies can reach this method, so losing a race cannot repeat a callback. */
    private fun Partial.column(index: Int): Field {
        fields.loadAt(index)?.let { return it }
        val candidate = template.copyColumn(index, columns, table, relationTypes)
        return if (fields.compareAndSetAt(index, null, candidate)) candidate else checkNotNull(fields.loadAt(index))
    }

    /**
     * Field.name is mutable. A previously returned field may have been renamed
     * to shadow a later property. Inspect live names in list order and use the
     * template only for fields which have never been exposed to application code.
     */
    fun firstNamed(name: String): Field {
        return when (val state = readState()) {
            is Complete -> state.fields.first { it.name == name }
            is Partial -> {
                for (index in 0 until template.size) {
                    val field = state.fields.loadAt(index)
                    if ((field?.name ?: template.propertyName(index)) == name) {
                        return field ?: state.column(index)
                    }
                }
                throw NoSuchElementException("Collection contains no element matching the predicate.")
            }
        }
    }

    /**
     * Iteration, backed views and mutations need ordinary ArrayList semantics.
     * Reuse every previously published slot. If a concurrent lookup publishes
     * slots first, discard the speculative list and retry using those slots.
     */
    private fun storage(): ArrayList<Field> {
        while (true) {
            val state = published.load()
            val fields = when (state) {
                is Complete -> return state.fields
                is Partial -> ArrayList<Field>(template.size).also { result ->
                    for (index in 0 until template.size) result.add(state.column(index))
                }
                null -> template.materialize(columns, table, relationTypes)
            }
            if (published.compareAndSet(state, Complete(fields))) return fields
        }
    }

    override val size: Int get() = (published.load() as? Complete)?.fields?.size ?: template.size
    override fun isEmpty(): Boolean = size == 0
    override fun get(index: Int): Field = when (val state = readState()) {
        is Complete -> state.fields[index]
        is Partial -> state.column(index)
    }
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
