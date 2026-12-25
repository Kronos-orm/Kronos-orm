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

package com.kotlinorm.beans.dsl

import kotlin.jvm.JvmName

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter

/**
 * KTable
 *
 * DSL Class of Kronos, which the compiler plugin use to generate the `set` code.
 * to set values, you can use following:
 * 1. `it.<field1> = value`
 * 2. `Field(columnName, optionalName).setValue(value)`
 * 3. `it::<field1>.setValue(value)`
 * 4. `setValue(Field(columnName, optionalName), value)`
 * 5. `it["columnName"] = value`
 *
 * for plusAssign and minusAssign, you can use
 * 1. `it.<field1> += inc` or `it.<field1> -= dec`
 * 2. `Field(columnName, optionalName) += inc` or `Field(columnName, optionalName) -= dec`
 * 3. `it["columnName"] += inc` or `it["columnName"] -= dec`
 * 4. `it::<field1> += inc` or `it::<field1> -= dec`
 *
 * @param T the type of the table
 */
open class KTableForSet<T : KPojo> {
    private var recordedFields: MutableList<Field>? = null
    private var recordedValues: MutableMap<Field, Any?>? = null

    /** Observing the public recorder exposes the first compiled assignment in declaration order. */
    val fields: MutableList<Field>
        get() = recordedFields ?: ArrayList<Field>(1).also { list ->
            firstSlot?.binding?.field?.let { list.add(it) }
            recordedFields = list
        }

    /** The mutable map remains authoritative once exposed, including a replacement with null. */
    val fieldParamMap: MutableMap<Field, Any?>
        get() = recordedValues ?: LinkedHashMap<Field, Any?>(2).also { values ->
            firstSlot?.binding?.let { binding -> values[checkNotNull(binding.field)] = binding.value }
            recordedValues = values
        }

    // Preserve the mutable recorder API without creating arithmetic lists for a scalar SET.
    private var increments: MutableList<Pair<Field, Number>>? = null
    private var decrements: MutableList<Pair<Field, Number>>? = null
    val plusAssignFields: MutableList<Pair<Field, Number>>
        get() = increments ?: ArrayList<Pair<Field, Number>>(1).also { increments = it }
    val minusAssignFields: MutableList<Pair<Field, Number>>
        get() = decrements ?: ArrayList<Pair<Field, Number>>(1).also { decrements = it }
    internal val hasArithmeticAssignments: Boolean
        get() = !increments.isNullOrEmpty() || !decrements.isNullOrEmpty()
    // A single compiler-produced setter already holds the target and the raw value.
    private var firstSlot: CompiledAssignment? = null
    private var moreSlots: MutableMap<Field, CompiledAssignment>? = null

    /** Any exposed collection could have been edited by the callback. Respect those edits. */
    internal val singleCompiledAssignment: CompiledAssignment?
        get() = if (recordedFields == null && recordedValues == null && !hasArithmeticAssignments) firstSlot else null

    /** Carry one raw value to its surviving SET assignment in UPDATE or ON CONFLICT. */
    internal class CompiledAssignment(val parameter: SqlExpr.Parameter, val binding: SqlSlotBinding) {
        /** Reserve the slot after earlier predicates and subqueries have claimed their ids. */
        fun attach(destination: SqlSlotBindings): SqlExpr.Parameter {
            val original = parameter.parameter as SqlParameter.SlotRef
            val slot = destination.bindDistinct(original, binding)
            return if (slot === original) parameter else SqlExpr.Parameter(slot)
        }
    }

    /** A custom recorder may replace the raw value after FIR emitted the original setter. */
    internal fun compiledAssignment(field: Field): CompiledAssignment? {
        val first = firstSlot
        return if (first != null && first.binding.field == field) first else moreSlots?.get(field)
    }

    operator fun Any?.plusAssign(@Suppress("UNUSED") other: Number) {}

    operator fun Any?.minusAssign(@Suppress("UNUSED") other: Number) {}

    /**
     * Sets the value of a Field with the given value.
     *
     * @param value the value to set the Field to
     * @return the updated value of the Field
     */
    @JvmName("FieldSetValue")
    fun Field.setValue(value: Any?) = setValue(this, value)

    /**
     * Adds a field to the collection of fields.
     *
     * @param property the field to be added
     */
    @Suppress("MemberVisibilityCanBePrivate")
    fun addField(property: Field) {
        fields += property
    }

    /**
     * Sets the value of a Field with the given value.
     *
     * @param property the Field to set the value for
     * @param value the value to set the Field to
     */
    fun setValue(property: Field, value: Any?) {
        // Materialize the earlier assignment before a replacement retires its slot.
        addField(property)
        val values = fieldParamMap
        if (firstSlot?.binding?.field == property) firstSlot = null else moreSlots?.remove(property)
        values[property] = value
    }

    /** The last assignment wins, even when it comes from a different FIR call site. */
    internal fun setCompiledSlot(property: Field, parameter: SqlExpr.Parameter, value: SqlSlotBinding) {
        val assignment = CompiledAssignment(parameter, value)
        // A custom Field may implement observable equality or hashing. Preserve its
        // original map insertion, as well as calls with separately supplied metadata.
        if (firstSlot == null && recordedFields == null && recordedValues == null &&
            value.field === property && property::class == Field::class
        ) {
            firstSlot = assignment
            return
        }
        setValue(property, value.value)
        if (firstSlot == null) {
            firstSlot = assignment
        } else {
            val others = moreSlots ?: mutableMapOf<Field, CompiledAssignment>().also { moreSlots = it }
            others[property] = assignment
        }
    }

    @Suppress("MemberVisibilityCanBePrivate", "UNUSED")
    fun setAssign(type: String, property: Field, value: Number) {
        addField(property)
        when (type) {
            "+" -> plusAssignFields += Pair(property, value)
            "-" -> minusAssignFields += Pair(property, value)
        }
    }

    companion object {
        /**
         * Creates a KTable instance with the given KPojo object as the data source and applies the given block to it.
         *
         * @param T The type of the KPojo object.
         * @param block The block of code to be applied to the KTable instance.
         * @return The resulting KTable instance after applying the block.
         */
        fun <T : KPojo> T.afterSet(block: KTableForSet<T>.(T) -> Unit) = KTableForSet<T>().block(this)
    }
}
