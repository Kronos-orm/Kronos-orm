/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.task.JdbcParameterTypeHints
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.jdbcNullParameterTypeHints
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
 * Build the same scalar VALUES node for previews and execution. The task exposes this AST
 * to interceptors, so the lists must reject mutations even after a JVM collection cast.
 */
internal fun singleRowStatement(
    table: String,
    columnNames: List<String>,
    properties: List<String>
): SqlDmlStatement.Insert {
    val columns = buildList(columnNames.size) { for (name in columnNames) add(SqlIdentifier.of(name)) }
    val row = buildList(properties.size) { for (name in properties) add(SqlExpr.Parameter(SqlParameter.Named(name))) }
    return SqlDmlStatement.Insert(SqlTable.Ident(table), columns, SqlInsertMode.Values(listOf(row)))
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

    // Allocate name snapshots only when the previous shape differs. The LRU still handles
    // alternating tables, default values and identity columns without recompiling their SQL.
    // Keep concrete, random-access snapshots for the two comparisons per column on repeated inserts.
    val columns = fields.mapTo(ArrayList(fields.size)) { it.columnName }
    val properties = fields.mapTo(ArrayList(fields.size)) { it.name }
    val shape = InsertShape(dialect, table, columns, properties)
    val template = insertTemplates[shape] ?: shape.compile().also { insertTemplates[shape] = it }
    lastInsertTemplate = template
    return template
}

/** Compile outside the cache lock, using only the snapshot even if the caller later renames fields. */
private fun InsertShape.compile(): InsertTemplate {
    val statement = singleRowStatement(table, columns, properties)
    val rendered = statement.toRenderedSql(SqlRenderContext(dialect = dialect))
    // Keep the core binder's lexical filter without reading the wrapper's dialect a second time.
    val parameters = NamedParameterUtils.parameterNames(rendered.sql)
    val keys = rendered.parameters.keys.filter { it in parameters.used }
    // Compare once per template. Repeated placeholders cannot use the unique-key order.
    val names = if (keys == parameters.ordered) parameters.ordered else keys
    return InsertTemplate(this, statement, rendered.sql, names)
}

/** Immutable SQL and binding order shared by inserts with identical physical and Kotlin names. */
internal class InsertTemplate(
    private val shape: InsertShape,
    private val statement: SqlDmlStatement.Insert,
    private val sql: String,
    private val names: List<String>
) {
    // Renderer keys are already unique; repeated placeholders refer to the same name.
    // Keep the parser list for identity checks, but index a flat array in the per-row
    // conversion loop. A template never retains actual values or a wrapper's codecs.
    private val bindingNames = names.toTypedArray()
    private val positions = bindingNames.indices.associateBy { bindingNames[it] }

    /**
     * Compare to the stored strings directly. Field identity is insufficient because a
     * dynamic model can rename or reorder its columns without replacing the field objects.
     */
    fun matches(dialect: SqlDialect, table: String, fields: List<Field>): Boolean {
        if (shape.table != table || shape.dialect != dialect || shape.columns.size != fields.size) return false
        return fields.indices.all { index ->
            val field = fields[index]
            field.columnName == shape.columns[index] && field.name == shape.properties[index]
        }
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
        var hasNull = false
        val row = Array<Any?>(bindingNames.size) { index ->
            val name = bindingNames[index]
            val value = toDatabaseParameterValue(wrapper, fieldMap, name, values[name])
            if (value == null) hasNull = true
            value
        }
        val parameters = InsertParameters(positions, row, names)
        // A codec may itself return null. Inspect converted values before deciding whether hints are needed.
        val hints = if (hasNull) fields.jdbcNullParameterTypeHints(parameters) else emptyMap()
        return KronosAtomicActionTask(
            sql,
            parameters,
            operationType = KOperationType.INSERT,
            statement = statement,
            stash = JdbcParameterTypeHints.stashFor(hints),
            generatedKeyField = generatedKey
        )
    }
}
