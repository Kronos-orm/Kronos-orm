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

/**
 * Cursor for constructor projections and explicit row callbacks. For example,
 * `select { Card(it.id, it.name) }` reads the same two positions on every row.
 * Bind their labels and stable descriptors once, but keep physical reads and
 * logical conversion inside the callback so skipped columns stay unread.
 */
internal class JdbcMapperCursor(
    private val resultSet: ResultSet,
    private val context: KronosStatementContext,
    private val singleRow: Boolean = false
) {
    private val metadata = resultSet.metaData
    private val columns = arrayOfNulls<Column>(metadata.columnCount)

    // Share only the driver's exact plain-class checks across callback rows.
    // Values and logical target bindings remain private to the owning column.
    private val plainTypes = if (singleRow) null else arrayOfNulls<Class<*>>(columns.size)
    private var resolvedLabels: MutableMap<String, Column>? = null
    private var arguments: Row? = null

    /**
     * A retained row must remain invalid even while another callback uses this
     * cursor. Disconnect the view on every exit, including mapper failures.
     */
    fun <T> map(
        number: Int,
        state: RowReadState,
        declared: Map<String, ResultColumnMetadata>,
        mapper: (KronosRow) -> T
    ): T {
        val row = if (!singleRow && mapper.isCompiledConstructorMapper()) {
            constructorArguments(number, state, declared)
        } else {
            Row(this, number, state, declared)
        }
        return try {
            mapper(row)
        } finally {
            row.invalidate()
        }
    }

    /**
     * The generated mapper cannot retain its argument. Reuse its view only on
     * this cursor and only after the previous invocation finished. A new Oracle
     * prefetch or a custom task replacing the descriptor map gets a fresh view.
     */
    private fun constructorArguments(
        number: Int,
        state: RowReadState,
        declared: Map<String, ResultColumnMetadata>
    ): Row {
        val previous = arguments
        if (previous != null && previous.state === state && previous.declared === declared) {
            previous.reopen(this, number)
            return previous
        }
        return Row(this, number, state, declared, constructorOnly = true).also { arguments = it }
    }

    /** Resolve labels lazily so a positional read never inspects unrelated columns. */
    private fun column(position: Int): Column {
        require(position in 1..columns.size) {
            "JDBC result column position $position is outside 1..${columns.size}"
        }
        return columns[position - 1] ?: Column(position, metadata.getColumnLabel(position)).also {
            columns[position - 1] = it
        }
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
        for (position in 1..columns.size) {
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
        if (labels.size < columns.size) labels[label] = resolved
        return resolved
    }

    private fun ambiguousLabel(label: String) = "Ambiguous JDBC result column label '$label'; use an SQL alias"

    /** Every callback has its own lifetime, independent of shared column state. */
    private class Row(
        private var cursor: JdbcMapperCursor?,
        var number: Int,
        val state: RowReadState,
        val declared: Map<String, ResultColumnMetadata>,
        private val constructorOnly: Boolean = false
    ) : KronosRow() {
        private fun active() = checkNotNull(cursor) { "KronosRow is only valid while its mapper is running" }

        override val rowNumber: Int
            get() {
                active()
                return number
            }

        override fun get(position: Int, targetType: KType): Any? {
            val column = active().column(position)
            return if (constructorOnly) column.readArgument(this, targetType) else column.read(this, targetType)
        }

        /** Reject recursive use of this same view. Nested queries own separate cursors. */
        fun reopen(owner: JdbcMapperCursor, index: Int) {
            check(cursor == null && constructorOnly) { "Constructor row is already active" }
            number = index
            cursor = owner
        }

        override fun get(label: String, targetType: KType): Any? = active().column(label).read(this, targetType)

        fun invalidate() {
            cursor = null
        }
    }

    /** The common path needs one physical value and one logical type per column. */
    private inner class Column(val position: Int, val label: String) {
        private var currentRow = -1
        private var raw: Any? = null
        private var decodedType: KType? = null
        private var decoded: Any? = null
        private var additional: MutableMap<KType, Any?>? = null
        private var binding: Binding? = null
        private var postgresGetter: PostgresGetter? = null

        /**
         * FIR gives each explicit argument its own SQL position, even for repeated
         * expressions. This read needs neither the callback's raw-value cache nor
         * its per-target memoization. Physical readers and overrides still run.
         */
        fun readArgument(row: Row, target: KType): Any? {
            // Bind only after FIR actually requests this position. PostgreSQL
            // has no Oracle LONG prefetch and keeps its registered readers live.
            if (binding == null) {
                postgresGetter = resultSet.withPostgresMetadata(context) { it.postgresGetter(position) }
            }
            val getter = postgresGetter
            val value = if (getter == null) row.state.readValue(resultSet, position, context, plainTypes)
            else context.config.columnMappers.readPostgresValue(resultSet, position, context, getter)
            return decodeCurrent(row, target, value)
        }

        /**
         * Advance lazily to this row. Commit the row number only after the
         * physical read succeeds, allowing a mapper to retry a failed read.
         * Multiple requested Kotlin types share the same raw SQL value.
         */
        fun read(row: Row, target: KType): Any? {
            if (currentRow == row.number) {
                // A failed conversion leaves a valid raw value for a retry.
                val first = decodedType
                if (first === target || first == target) return decoded
                if (first != null) return readAdditional(row, target)
            } else {
                raw = row.state.readValue(resultSet, position, context, plainTypes)
                currentRow = row.number
                decodedType = null
                additional?.clear()
            }
            // Commit the decoded type only on success, including a decoded NULL.
            val value = decodeCurrent(row, target, raw)
            decoded = value
            decodedType = target
            return value
        }

        /**
         * Constructor expressions repeat a position and type against planner-owned
         * labels. Keep this path independent of label lookup and binding construction.
         * A mutable descriptor map or a different target must resolve again.
         */
        private fun decodeCurrent(row: Row, target: KType, value: Any?): Any? {
            if (singleRow) return decodeOnce(row, target)
            val previous = binding
            if (previous != null && previous.fixedLabels === row.declared && previous.matches(target)) {
                return previous.decode(value, context)
            }
            return bind(row.declared, target, previous).decode(value, context)
        }

        /** Recheck mutable maps even if the previous row supplied no descriptor. */
        private fun bind(
            declared: Map<String, ResultColumnMetadata>,
            target: KType,
            previous: Binding?
        ): Binding {
            val source = declared.columnMetadata(label)
            if (previous != null && previous.source === source && previous.matches(target)) return previous
            val fixed = if (declared.hasFixedResultLabels()) declared else null
            return Binding(target, source, label, fixed).also { binding = it }
        }

        /**
         * firstOrNull and additional targets have no following row to
         * amortize a Binding allocation. Still resolve the physical label,
         * honor its current storage policy and validate the decoded type.
         * The caller memoizes a successful result only within the live row.
         */
        private fun decodeOnce(row: Row, target: KType): Any? {
            val source = row.declared.columnMetadata(label)
            val descriptor = resultColumnForType(target, source, label)
            return decodeResult(raw, descriptor, context, target.exactResultClass(), target, label)
        }

        /** Only callbacks asking for several types at one position need this extra cache. */
        private fun readAdditional(row: Row, target: KType): Any? {
            val cache = additional ?: HashMap<KType, Any?>().also { additional = it }
            if (cache.containsKey(target)) return cache[target]
            return decodeOnce(row, target).also { cache[target] = it }
        }
    }

    /** Never cache a mutable field policy or the classifier of a user-supplied KType. */
    private class Binding(
        private val target: KType,
        val source: ResultColumnMetadata?,
        private val label: String,
        val fixedLabels: Map<String, ResultColumnMetadata>?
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
