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
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.atomicArrayOfNulls
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * The generated holder stores a factory, never its result. For example,
 * `generatedRelationType<List<Child?>?>()` captures the concrete classifier,
 * variance and nested nullability without creating an entity or a KType.
 */
inline fun <reified T> generatedRelationType(): () -> KType = { typeOf<T>() }

/**
 * One immutable table per entity declaration. A generic KType can expose
 * writable argument storage on the JVM. Every new field must therefore
 * invoke its factory independently, even for two identical property types.
 */
class GeneratedRelationTypes(vararg factories: () -> KType) : (Int) -> KType {
    private val sources = factories.copyOf()
    internal val size get() = sources.size

    override fun invoke(index: Int): KType = sources[index]()
}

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
    // One index per generated entity type. Reverse insertion preserves the first
    // declaration for duplicate names, just like List.first on the original list.
    private val firstIndex = HashMap<String, Int>(seeds.size).apply {
        for (index in seeds.indices.reversed()) put(seeds[index].field.name, index)
    }

    /** Valid until a row renames a field or publishes its structural list. */
    internal fun originalIndex(name: String): Int = firstIndex[name]
        ?: throw NoSuchElementException("Collection contains no element matching the predicate.")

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
        return columnsForRow { relationTypes[it] }
    }

    /** FIR supplies the holder's factories once, in non-column declaration order. */
    fun newColumnsFromRelations(types: GeneratedRelationTypes): MutableList<Field> {
        require(types.size == relationCount) { "Expected $relationCount relationship types" }
        return columnsForRow(types)
    }

    /**
     * Capture built-in strategies before the entity escapes. Custom strategies
     * can throw or even replace either strategy during a callback. In that case
     * evaluate every dynamic name immediately, in constructor argument order.
     */
    private fun columnsForRow(relationTypes: ((Int) -> KType)?): MutableList<Field> {
        val columns = if (inheritsColumns) Kronos.naming.column else Naming.NONE
        val table = if (inheritedTable) Kronos.naming.table else Naming.NONE
        return if (columns is Naming && table is Naming) {
            DeferredColumns(this, columns, table, relationTypes)
        } else {
            materialize(null, null, relationTypes)
        }
    }

    /**
     * Copy every seed exactly once per published list. Null strategies select the
     * eager custom path for both names, since one callback can replace the other.
     * The detached field retains annotations, KTypes, primary keys and immutable descriptors.
     */
    internal fun materialize(columns: Naming?, table: Naming?, relationTypes: ((Int) -> KType)?): ArrayList<Field> {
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
        relationTypes: ((Int) -> KType)?
    ): Field {
        val seed = seeds[index]
        val columnName = seed.columnName(columns)
        val tableName = when {
            !inheritedTable -> seed.field.tableName
            table == null -> Kronos.naming.table.k2db(seed.field.tableName)
            table == Naming.LINE_HUMP -> snakeTable
            else -> seed.field.tableName
        }
        // Never retain a mutable policy or a parameterized relation type from another row.
        val type = if (seed.relationIndex >= 0 && relationTypes != null) {
            relationTypes(seed.relationIndex)
        } else {
            seed.field.kType
        }
        // Seeds are private base Fields. Pass every property directly so a lazy
        // column read never enters the general Field.copy default-argument dispatch.
        val source = seed.field
        return Field(
            columnName, source.name, source.type, source.primaryKey, source.dateFormat,
            tableName, source.cascade?.detached(), type, source.ignoreRules, source.isColumn,
            source.length, source.scale, source.defaultValue, source.nullable,
            source.serializable, source.kDoc, source.typeInfo
        )
    }

    // An inherited table has the same raw name for every field in the model.
    private val snakeTable = if (inheritedTable && seeds.isNotEmpty()) Naming.LINE_HUMP.k2db(seeds.first().field.tableName) else ""

    private class ColumnSeed(val field: Field, val inherited: Boolean, val relationIndex: Int) {
        private val snakeName = if (inherited) Naming.LINE_HUMP.k2db(field.name) else field.columnName

        /** Literal names bypass both global strategies, even when the spelling matches the Kotlin property. */
        fun columnName(strategy: Naming?): String = when {
            !inherited -> field.columnName
            strategy == null -> Kronos.naming.column.k2db(field.name)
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
    if (this is DeferredColumns) firstNamed(name) else scanByName(name)

/** Keep iterators for custom lists and fully published rows off the generated lookup path. */
private fun List<Field>.scanByName(name: String): Field = first { it.name == name }

/** A row advances from empty to a sparse set of fields or a complete list. */
private sealed interface ColumnState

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
    private val relationTypes: ((Int) -> KType)?,
) : ColumnPublication<ColumnState>(), MutableList<Field>, RandomAccess {
    private class Complete(val fields: ArrayList<Field>) : ColumnState

    /**
     * A range normally reads one property twice. A scalar SELECT also reads
     * the output column. Keep these first two descriptors without allocating
     * an atomic array sized for every field in the entity.
     */
    private class Sparse(val index: Int, val field: Field, val first: Sparse?) : ColumnState {
        fun get(index: Int): Field? {
            if (index == this.index) return field
            val earlier = first ?: return null
            return if (index == earlier.index) earlier.field else null
        }
    }

    /** Seed both published descriptors before making indexed access visible. */
    private class Partial(size: Int, pair: Sparse) : ColumnState {
        val fields = atomicArrayOfNulls<Field>(size).also {
            val first = checkNotNull(pair.first)
            it.storeAt(first.index, first.field)
            it.storeAt(pair.index, pair.field)
        }
    }

    /**
     * Resolve a descriptor outside the publication monitor. If a reader races
     * to publish another field or a complete list, retain its identities. Keep
     * at most two sparse entries so wider models still get constant-time lookup.
     */
    private fun column(initial: ColumnState?, index: Int): Field {
        if (initial is Complete) return initial.fields[index]
        if (initial is Partial) return initial.column(index)
        val sparse = initial as Sparse?
        sparse?.get(index)?.let { return it }
        return missingColumn(sparse, index)
    }

    /** Publish a missing descriptor once. Races retain the winning instance for this row. */
    private fun missingColumn(sparse: Sparse?, index: Int): Field {
        if (sparse?.first != null) return publishColumn(sparse, index, null)

        val field = template.copyColumn(index, columns, table, relationTypes)
        if (publishState(sparse, Sparse(index, field, sparse))) return field
        return publishColumn(checkNotNull(publishedState()), index, field)
    }

    /**
     * Upgrade a full sparse row, or reconcile a competing publication. A relation
     * type factory can resolve sibling fields recursively. Reuse its candidate
     * on a retry and prefer the already-published identity for the same index.
     */
    private fun publishColumn(initial: ColumnState, index: Int, candidate: Field?): Field {
        var state = initial
        while (state is Sparse) {
            state.get(index)?.let { return it }
            if (state.first != null) {
                val partial = Partial(template.size, state)
                if (publishState(state, partial)) return partial.column(index, candidate)
            } else {
                // Only a lost first publication can leave one sibling in the row.
                val field = checkNotNull(candidate)
                if (publishState(state, Sparse(index, field, state))) return field
            }
            state = checkNotNull(publishedState())
        }
        return if (state is Complete) state.fields[index] else (state as Partial).column(index, candidate)
    }

    /** Only built-in strategies can reach this method, so losing a race cannot repeat a callback. */
    private fun Partial.column(index: Int, prepared: Field? = null): Field {
        fields.loadAt(index)?.let { return it }
        val candidate = prepared ?: template.copyColumn(index, columns, table, relationTypes)
        return if (fields.compareAndSetAt(index, null, candidate)) candidate else checkNotNull(fields.loadAt(index))
    }

    /**
     * Reuse the name index until a rename or list mutation makes it stale.
     * Once the original index is known, check the two published slots directly.
     * An indexed reader may have seen a later duplicate first, so matching only
     * the string on the most recently returned Field would be incorrect.
     */
    fun firstNamed(name: String): Field {
        val state = publishedState()
        if (state == null) return missingColumn(null, template.originalIndex(name))
        if (state !is Sparse || state.renamed() || state.first?.renamed() == true) {
            return firstLiveField(state, name)
        }
        val index = template.originalIndex(name)
        return state.get(index) ?: missingColumn(state, index)
    }

    /** A row can rename a published field without changing the list itself. */
    private fun Sparse.renamed(): Boolean = field.name != template.propertyName(index)

    /**
     * Read published names without creating unrelated fields. A complete row
     * may have been reordered or resized, so its backing list is authoritative.
     */
    private fun firstLiveField(state: ColumnState, name: String): Field {
        if (state is Complete) return state.fields.scanByName(name)
        for (index in 0 until template.size) {
            val existing = if (state is Sparse) state.get(index) else (state as Partial).fields.loadAt(index)
            if ((existing?.name ?: template.propertyName(index)) == name) {
                return existing ?: column(state, index)
            }
        }
        throw NoSuchElementException("Collection contains no element matching the predicate.")
    }

    /**
     * Iteration, backed views and mutations need ordinary ArrayList semantics.
     * Reuse every previously published slot. If a concurrent lookup publishes
     * slots first, discard the speculative list and retry using those slots.
     */
    private fun storage(): ArrayList<Field> {
        while (true) {
            val state = publishedState()
            val fields = when (state) {
                is Complete -> return state.fields
                is Sparse -> ArrayList<Field>(template.size).also { result ->
                    for (index in 0 until template.size) {
                        result.add(state.get(index) ?: template.copyColumn(index, columns, table, relationTypes))
                    }
                }
                is Partial -> ArrayList<Field>(template.size).also { result ->
                    for (index in 0 until template.size) result.add(state.column(index))
                }
                null -> template.materialize(columns, table, relationTypes)
            }
            if (publishState(state, Complete(fields))) return fields
        }
    }

    override val size: Int get() = (publishedState() as? Complete)?.fields?.size ?: template.size
    override fun isEmpty(): Boolean = size == 0
    override fun get(index: Int): Field = column(publishedState(), index)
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
