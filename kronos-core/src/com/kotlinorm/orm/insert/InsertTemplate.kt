/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.parser.ParameterPositions
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.jdbcNullType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.utils.LRUCache
import com.kotlinorm.utils.OrderedEntitySnapshot
import com.kotlinorm.utils.toDatabaseParameterValue
import kotlin.concurrent.Volatile

/** Copy names, never mutable Field objects. Defaults and generated identities can change the column list per row. */
internal data class InsertShape(
    val dialect: SqlDialect,
    val table: String,
    val columns: ArrayList<String>,
    val properties: ArrayList<String>
)

private val insertTemplates = LRUCache<InsertShape, InsertTemplate>()

// A run of independent inserts usually repeats one column layout. Publish the complete
// immutable template in one write. Concurrent writers may only affect the next hit rate.
@Volatile
private var lastInsertTemplate: InsertTemplate? = null

/**
 * Canonical VALUES tree and its direct JDBC layout. A row has one ordinal for every
 * physical column, even when a property is repeated. Named SQL exposes one value per
 * distinct property. The parser may copy the array directly only for a bijection.
 */
internal class InsertSlotLayout(
    val statement: SqlDmlStatement.Insert,
    override val positions: Map<String, Int>,
    val orderedNames: List<String>
) : ParameterPositions {
    // INSERT already holds the parser's frozen order for a bijective layout.
    override fun matchesOrder(names: List<String>): Boolean = names === orderedNames
}

/**
 * Plain VALUES inserts contain only scalar placeholders. Compile that shape through the
 * normal dialect renderer and parameter parser once. No row, wrapper or field is retained.
 * INSERT SELECT uses a separate planner because its expressions can change between calls.
 */
internal fun insertTemplate(
    wrapper: KronosDataSourceWrapper,
    table: String,
    fields: List<Field>
): InsertTemplate {
    val dialect = wrapper.sqlDialect
    val last = lastInsertTemplate
    if (last != null && last.matches(dialect, table, fields)) return last

    return resolveInsertTemplate(dialect, table, fields)
}

/** The row, policy values and target columns are resolved before converting any values. */
internal fun bindInsertRow(
    wrapper: KronosDataSourceWrapper,
    table: String,
    columns: List<Field>,
    values: Map<String, Any?>,
    fieldMap: Map<String, Field>,
    generatedKey: Field?
): KronosAtomicActionTask {
    val dialect = wrapper.sqlDialect
    val last = lastInsertTemplate
    // Most rows keep the same shape. Compare only inserted columns, without first
    // copying a list that excludes an identity key or a database default.
    if (last != null && last.matches(dialect, table, columns, values)) {
        return last.bind(wrapper, values, fieldMap, columns, generatedKey)
    }
    val fields = columns.insertableFields(values)
    return resolveInsertTemplate(dialect, table, fields).bind(wrapper, values, fieldMap, fields, generatedKey)
}

/** SELECT mappings can explicitly set a defaulted column. Identity keys remain conditional. */
private fun Field.omitted(values: Map<String, Any?>, includeDefaults: Boolean): Boolean =
    !isColumn || ((primaryKey == PrimaryKeyType.IDENTITY || (!includeDefaults && defaultValue != null)) && values[name] == null)

/** Materialize the list only on a shape miss or when a caller requests the columns themselves. */
internal fun List<Field>.insertableFields(values: Map<String, Any?>, includeDefaults: Boolean = false): List<Field> {
    val omittedIndex = indexOfFirst { it.omitted(values, includeDefaults) }
    if (omittedIndex < 0) return this
    val selected = ArrayList<Field>(size - 1)
    for (index in 0 until omittedIndex) selected.add(this[index])
    for (index in omittedIndex + 1 until size) {
        val field = this[index]
        if (!field.omitted(values, includeDefaults)) selected.add(field)
    }
    return selected
}

/** Snapshot names in one pass on a miss. No field, wrapper or execution value enters the cache. */
private fun resolveInsertTemplate(dialect: SqlDialect, table: String, fields: List<Field>): InsertTemplate {
    val columns = ArrayList<String>(fields.size)
    val properties = ArrayList<String>(fields.size)
    for (field in fields) {
        columns.add(field.columnName)
        properties.add(field.name)
    }
    val shape = InsertShape(dialect, table, columns, properties)
    val template = insertTemplates[shape] ?: shape.compile().also { insertTemplates[shape] = it }
    lastInsertTemplate = template
    return template
}

/**
 * Compile the slot tree once for the final column layout. Lower slot ids to public
 * parameter names once as well, so interceptors can still read and edit e.g. :id.
 * Both forms share their table and column nodes. JDBC executes the named form without
 * creating a SqlSlotBindings map, rewriting syntax or re-rendering for each batch row.
 */
private fun InsertShape.compile(): InsertTemplate {
    val identifiers = buildList(columns.size) { for (column in columns) add(SqlIdentifier.of(column)) }
    val row = buildList(properties.size) {
        for (index in properties.indices) add(SqlExpr.Parameter(SqlParameter.SlotRef("insert_values", index)))
    }
    val slots = SqlDmlStatement.Insert(SqlTable.Ident(table), identifiers, SqlInsertMode.Values(listOf(row)))
    val namedRow = buildList(row.size) {
        for (cell in row) {
            val slot = cell.parameter as SqlParameter.SlotRef
            add(SqlExpr.Parameter(SqlParameter.Named(properties[slot.slotId])))
        }
    }
    val statement = slots.copy(mode = SqlInsertMode.Values(listOf(namedRow)))
    val rendered = statement.toRenderedSql(SqlRenderContext(dialect = dialect))
    val parameters = NamedParameterUtils.parameterNames(rendered.sql)
    // Duplicate property names must retain distinct AST slots but bind one converted value.
    val keys = rendered.parameters.keys.filter { it in parameters.used }
    val names = if (keys == parameters.ordered) parameters.ordered else keys
    val positions = buildMap(names.size) { for (index in names.indices) put(names[index], index) }
    return InsertTemplate(this, statement, rendered.sql, InsertSlotLayout(slots, positions, names))
}

/** Immutable SQL and binding order shared by inserts with identical physical and Kotlin names. */
internal class InsertTemplate(
    private val shape: InsertShape,
    val statement: SqlDmlStatement.Insert,
    private val sql: String,
    private val layout: InsertSlotLayout
) {
    // Use a flat name vector on the hot path. The parser order above is retained by
    // identity for direct array copies, including each entry of a JDBC batch.
    private val bindingNames = layout.orderedNames.toTypedArray()
    private val ordinalBindings = layout.orderedNames == shape.properties

    /**
     * Bind by final physical position after identity and default omission. Reuse the
     * entire VALUES tree for a fresh destination. Sharing a destination across rows
     * reserves distinct ids without ever editing the cached row.
     */
    fun bindSlots(fields: List<Field>, values: Map<String, Any?>, slots: SqlSlotBindings): SqlDmlStatement.Insert {
        var changed: MutableList<SqlExpr>? = null
        val row = (layout.statement.mode as SqlInsertMode.Values).values.single()
        for (index in row.indices) {
            val original = (row[index] as SqlExpr.Parameter).parameter as SqlParameter.SlotRef
            val field = fields[index]
            val slot = slots.bindDistinct(original, SqlSlotBinding(values[shape.properties[original.slotId]], field))
            if (slot == original) continue
            val replacement = changed ?: row.toMutableList().also { changed = it }
            replacement[index] = SqlExpr.Parameter(slot)
        }
        return changed?.let { statement.copy(mode = SqlInsertMode.Values(listOf(it))) } ?: layout.statement
    }

    /**
     * Compare to the stored strings directly. Field identity is insufficient because a
     * dynamic model can rename or reorder its columns without replacing the field objects.
     */
    fun matches(
        dialect: SqlDialect,
        table: String,
        fields: List<Field>,
        values: Map<String, Any?>? = null
    ): Boolean {
        if (shape.table != table || shape.dialect != dialect || shape.columns.size > fields.size) return false
        var position = 0
        for (index in fields.indices) {
            val field = fields[index]
            if (values != null && field.omitted(values, includeDefaults = false)) {
                // A second field with the same property might own the JDBC null hint.
                // Resolve an explicit list for this unusual mapping.
                if (field.name in layout.positions) return false
                continue
            }
            if (position == shape.columns.size || field.columnName != shape.columns[position] ||
                field.name != shape.properties[position]) return false
            position++
        }
        return position == shape.columns.size
    }

    /**
     * Bind only placeholders present in the rendered SQL, in the same order as the ordinary
     * renderer. Codecs, generated keys and JDBC null hints depend on this particular row.
     * Every call returns its own mutable task state, even when the template is shared.
     */
    fun bind(
        wrapper: KronosDataSourceWrapper,
        values: Map<String, Any?>,
        fieldMap: Map<String, Field>,
        fields: List<Field>,
        generatedKey: Field?
    ): KronosAtomicActionTask {
        var firstNull = -1
        val ordered = values as? OrderedEntitySnapshot
        val row = Array<Any?>(bindingNames.size) { index ->
            val name = bindingNames[index]
            // A matching ordinal can itself be null. Never look up a second value in that case.
            val raw = if (ordered == null) values[name] else ordered.valueAtOrByName(index, name)
            val value = toDatabaseParameterValue(wrapper, fieldMap, name, raw)
            if (value == null && firstNull < 0) firstNull = index
            value
        }
        // A codec may itself return null. Inspect converted values before deciding whether hints are needed.
        val hints = if (firstNull < 0) emptyMap() else nullHints(fields, row, firstNull)
        return KronosAtomicActionTask(
            sql,
            InsertParameters(layout, row),
            operationType = KOperationType.INSERT,
            statement = statement,
            stash = JdbcParameterTypeHints.stashFor(hints),
            generatedKeyField = generatedKey
        )
    }

    /**
     * On aligned rows the converted array identifies nullable positions directly.
     * Omitted columns and duplicate names require the ordinary name-based lookup.
     * Read JDBC types from the current row's fields only after codec conversion.
     */
    private fun nullHints(
        fields: List<Field>,
        row: Array<Any?>,
        firstNull: Int
    ): Map<String, Int> {
        if (!ordinalBindings || fields.size != row.size) return nullHintsByName(fields, row)
        var hints: MutableMap<String, Int>? = null
        for (index in firstNull until row.size) {
            if (row[index] != null) continue
            val field = fields[index]
            if (field.name != bindingNames[index]) return nullHintsByName(fields, row)
            val type = field.jdbcNullType() ?: continue
            if (hints == null) hints = linkedMapOf()
            hints[bindingNames[index]] = type
        }
        return hints ?: emptyMap()
    }

    /**
     * Identity and default omissions shift ordinals. Use the existing layout for one
     * lookup per field and inspect the converted row directly, without materializing
     * map entries or a temporary list of pairs. Preserve last typed duplicate wins.
     */
    private fun nullHintsByName(fields: List<Field>, row: Array<Any?>): Map<String, Int> {
        var hints: MutableMap<String, Int>? = null
        for (field in fields) {
            val position = layout.positions[field.name] ?: continue
            if (row[position] != null) continue
            val type = field.jdbcNullType() ?: continue
            if (hints == null) hints = linkedMapOf()
            hints[field.name] = type
        }
        return hints ?: emptyMap()
    }
}
