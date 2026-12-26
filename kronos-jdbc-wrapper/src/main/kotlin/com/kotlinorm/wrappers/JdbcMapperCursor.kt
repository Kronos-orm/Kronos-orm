/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.wrappers

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.ResultColumnMetadata
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.orm.select.isCompiledConstructorMapper
import com.kotlinorm.utils.JdbcColumnDecoder
import com.kotlinorm.wrappers.KronosResultMappers.RowReadState
import java.sql.ResultSet
import kotlin.reflect.KType

private typealias JdbcRowMapper<T> = (KronosRow) -> T

/**
 * Cursor for constructor projections and explicit row callbacks. For example,
 * `select { Card(it.id, it.name) }` reads the same two positions on every row.
 * Bind their labels and stable descriptors once, but keep physical reads and
 * logical conversion inside the callback so skipped columns stay unread.
 */
internal class JdbcMapperCursor(
    private val resultSet: ResultSet,
    private val context: KronosStatementContext,
    private val singleRow: Boolean = false,
    mapper: JdbcRowMapper<Any?>? = null
) {
    private val metadata = resultSet.metaData
    private val width = metadata.columnCount
    // A callback may revisit any column. FIR reads each argument exactly once.
    // Allocate only the layout in use, and neither for a single generated row.
    private var columns: Array<Column?>? = null
    private var bindings: Array<Binding?>? = null

    // Share only the driver's exact plain-class checks across callback rows.
    // Values and logical target bindings remain private to the owning column.
    private var plainTypes: Array<Class<*>?>? = null
    private var resolvedLabels: MutableMap<String, Column>? = null

    // A callback may retain the view, but it never owns the query descriptors or
    // the Oracle prefetch buffer. Keep those on the active cursor, one per query.
    private var number = -1
    private lateinit var state: RowReadState
    private var declared: Map<String, ResultColumnMetadata> = emptyMap()
    // Only the exact mapper supplied by the compiler may reuse a positional
    // view. A decorator, even around that mapper, is a public callback.
    private val constructorMapper = mapper?.takeIf { it.isCompiledConstructorMapper() }
    private var arguments: Row? = null

    /**
     * All public callbacks receive distinct, detachable views. A retained view
     * must stay invalid while the next callback runs. Nested queries use their
     * own cursor and cannot overwrite this row's index, labels or prefetch.
     */
    fun <T> map(
        number: Int,
        state: RowReadState,
        declared: Map<String, ResultColumnMetadata>,
        mapper: JdbcRowMapper<T>
    ): T {
        check(this.number == -1) { "A JDBC row is already active on this cursor" }
        val row = if (mapper === constructorMapper) constructorArguments(state, declared) else Row(this)
        this.number = number
        this.state = state
        this.declared = declared
        return try {
            mapper(row)
        } finally {
            row.invalidate()
            this.number = -1
        }
    }

    /**
     * Only the compiler's private mapper reads distinct positions without
     * exposing the row. Keep a new prefetch or replacement map on a fresh view.
     */
    private fun constructorArguments(state: RowReadState, declared: Map<String, ResultColumnMetadata>): Row {
        val previous = arguments
        if (previous != null && this.state === state && this.declared === declared) {
            previous.reopen(this)
            return previous
        }
        return Row(this).also { arguments = it }
    }

    /** Every public positional read is one-based, including a rewritten projection. */
    private fun checkPosition(position: Int) {
        require(position in 1..width) { "JDBC result column position $position is outside 1..$width" }
    }

    /** Resolve labels lazily so a positional read never inspects unrelated columns. */
    private fun column(position: Int): Column {
        checkPosition(position)
        val layout = columns ?: arrayOfNulls<Column>(width).also { columns = it }
        return layout[position - 1] ?: Column(position, metadata.getColumnLabel(position)).also {
            layout[position - 1] = it
        }
    }

    /**
     * FIR assigns distinct positions even to duplicate expressions in a JOIN.
     * Reuse the bound physical getter and logical decoder, never the raw value.
     * A single DTO has no subsequent read to justify even a slot array.
     */
    private fun readArgument(position: Int, target: KType): Any? {
        checkPosition(position)
        if (singleRow) {
            val label = metadata.getColumnLabel(position)
            val raw = state.readValue(resultSet, position, context)
            return decodeOnce(target, label, raw)
        }
        val layout = bindings ?: arrayOfNulls<Binding>(width).also { bindings = it }
        val previous = layout[position - 1]
        if (previous != null && previous.fixedLabels === declared && previous.matches(target)) {
            val value = readPhysical(position, previous.getter)
            return previous.decode(value, context)
        }
        return bindArgument(position, target, layout, previous)
    }

    /**
     * Resolve a physical getter once per ordinal, independently of mutable
     * storage declarations. A registered reader can change the descriptor
     * during a read, so recheck the source only after obtaining the value.
     */
    private fun bindArgument(
        position: Int,
        target: KType,
        layout: Array<Binding?>,
        previous: Binding?
    ): Any? {
        val label = previous?.label ?: metadata.getColumnLabel(position)
        val getter = if (previous == null) metadata.physicalGetter(context, position) else previous.getter
        val value = readPhysical(position, getter)
        val binding = bind(target, label, previous, getter)
        layout[position - 1] = binding
        return binding.decode(value, context)
    }

    /**
     * A bound getter never needs the generic reader's class hints. Allocate
     * those only for a repeated, unbound read. Oracle LONG prefetch and custom
     * readers still take priority over generic physical classification.
     */
    private fun readPhysical(position: Int, getter: JdbcPhysicalGetter?): Any? {
        if (getter != null) return context.config.columnMappers.readPhysicalValue(resultSet, position, context, getter)
        if (singleRow) return state.readValue(resultSet, position, context)
        val hints = plainTypes ?: arrayOfNulls<Class<*>>(width).also { plainTypes = it }
        return state.readValue(resultSet, position, context, hints)
    }

    /**
     * An exact match takes precedence over differently cased names, even if
     * those appeared earlier. A repeated exact name is always ambiguous. Keep
     * both counts in the same scan without creating lists of matching indices.
     */
    private fun resolveLabel(label: String): Column {
        require(label.isNotBlank()) { "JDBC result column label must not be blank" }
        var exact: Column? = null
        var fallback: Column? = null
        var ambiguous = false
        for (position in 1..width) {
            val candidate = column(position)
            if (candidate.label == label) {
                require(exact == null) { ambiguousLabel(label) }
                exact = candidate
            } else if (candidate.label.equals(label, ignoreCase = true)) {
                // Defer a folded-name conflict until we know no exact name exists.
                if (fallback != null) ambiguous = true
                fallback = candidate
            }
        }
        if (exact != null) return exact
        require(!ambiguous) { ambiguousLabel(label) }
        return requireNotNull(fallback) { "No JDBC result column with label '$label'" }
    }

    /**
     * Repeated label reads in a join reuse the physical position. Cache only
     * successful exact spellings of the request, since "id" and "ID" may name
     * different columns. Bound the cache even for dynamically generated labels.
     */
    private fun column(label: String): Column {
        // A single-row projection never needs a label index.
        if (singleRow) return resolveLabel(label)
        val index = resolvedLabels
        index?.get(label)?.let { return it }
        val resolved = resolveLabel(label)
        val labels = index ?: HashMap<String, Column>().also { resolvedLabels = it }
        if (labels.size < width) labels[label] = resolved
        return resolved
    }

    private fun ambiguousLabel(label: String) = "Ambiguous JDBC result column label '$label'; use an SQL alias"

    /**
     * One nullable reference is enough to enforce the public lifetime. In
     * particular, an escaped row retains no descriptor map or JDBC objects
     * after its callback exits. Only the private constructor view can reopen.
     */
    private class Row(private var cursor: JdbcMapperCursor?) : KronosRow() {
        private fun active() = checkNotNull(cursor) { "KronosRow is only valid while its mapper is running" }

        override val rowNumber: Int get() = active().number

        override fun get(position: Int, targetType: KType): Any? {
            val owner = active()
            if (owner.arguments === this) return owner.readArgument(position, targetType)
            return owner.column(position).read(targetType)
        }

        override fun get(label: String, targetType: KType): Any? = active().column(label).read(targetType)

        fun reopen(owner: JdbcMapperCursor) {
            check(cursor == null && owner.arguments === this) { "Constructor row is already active" }
            cursor = owner
        }

        fun invalidate() {
            cursor = null
        }
    }

    /** Only general callbacks need to memoize repeated reads of the same cell. */
    private inner class Column(val position: Int, val label: String) {
        private var currentRow = -1
        private var raw: Any? = null
        private var decodedType: KType? = null
        private var decoded: Any? = null
        private var additional: MutableMap<KType, Any?>? = null
        private var binding: Binding? = null
        private var getter: JdbcPhysicalGetter? = null

        /**
         * Advance lazily to this row. Commit the row number only after the
         * physical read succeeds, allowing a mapper to retry a failed read.
         * Multiple requested Kotlin types share the same raw SQL value.
         */
        fun read(target: KType): Any? {
            if (currentRow == number) {
                // A failed conversion leaves a valid raw value for a retry.
                val first = decodedType
                if (first === target || first == target) return decoded
                if (first != null) return readAdditional(target)
            } else {
                // Resolving a label can visit unrelated columns. Bind only when a
                // callback actually reads this one, independently of the target type.
                if (currentRow < 0 && !singleRow) {
                    getter = metadata.physicalGetter(context, position)
                }
                // Physical and vendor registrations can still change between rows.
                raw = readPhysical(position, getter)
                currentRow = number
                decodedType = null
                additional?.clear()
            }
            // Commit the decoded type only on success, including a decoded NULL.
            val value = decodeCurrent(target, raw)
            decoded = value
            decodedType = target
            return value
        }

        /** Only immutable labels and an identical logical type can reuse a bound decoder. */
        private fun decodeCurrent(target: KType, value: Any?): Any? {
            if (singleRow) return decodeOnce(target, label, value)
            val previous = binding
            if (previous != null && previous.fixedLabels === declared && previous.matches(target)) {
                return previous.decode(value, context)
            }
            val current = bind(target, label, previous, null)
            binding = current
            return current.decode(value, context)
        }

        /** Only callbacks asking for several types at one position need this extra cache. */
        private fun readAdditional(target: KType): Any? {
            val cache = additional ?: HashMap<KType, Any?>().also { additional = it }
            if (cache.containsKey(target)) return cache[target]
            return decodeOnce(target, label, raw).also { cache[target] = it }
        }
    }

    /** Recheck mutable maps even if the previous row supplied no descriptor. */
    private fun bind(
        target: KType,
        label: String,
        previous: Binding?,
        getter: JdbcPhysicalGetter?
    ): Binding {
        val source = declared.columnMetadata(label)
        if (previous != null && previous.source === source && previous.matches(target)) return previous
        val fixed = if (declared.hasFixedResultLabels()) declared else null
        return Binding(target, source, label, fixed, getter)
    }

    /** First-row and additional target conversions do not need a reusable decoder. */
    private fun decodeOnce(target: KType, label: String, raw: Any?): Any? {
        val source = declared.columnMetadata(label)
        val descriptor = resultColumnForType(target, source, label)
        return decodeResult(raw, descriptor, context, target.exactResultClass(), target, label)
    }

    /** Never cache a mutable field policy or the classifier of a user-supplied KType. */
    private class Binding(
        private val target: KType,
        val source: ResultColumnMetadata?,
        val label: String,
        val fixedLabels: Map<String, ResultColumnMetadata>?,
        val getter: JdbcPhysicalGetter?
    ) {
        private val decoder = resultColumnForType(target, source, label)?.let(::JdbcColumnDecoder)
        private val exact = target.exactResultClass()
        private val stable = exact != null &&
            (source == null || source.type.javaClass === target.javaClass) &&
            (source?.field?.let { it.javaClass === Field::class.java } != false)

        fun matches(type: KType): Boolean = stable && target === type

        /** Re-evaluate codecs for every value, retaining full validation for nulls, generics and subtypes. */
        fun decode(raw: Any?, context: KronosStatementContext): Any? {
            // A custom codec may intentionally produce null for a non-null input.
            val value = if (decoder == null) raw else decoder.decode(raw, context.dbType)
            return if (value != null && value.javaClass === exact) value
            else requireResultValueType(value, target, label)
        }
    }
}
