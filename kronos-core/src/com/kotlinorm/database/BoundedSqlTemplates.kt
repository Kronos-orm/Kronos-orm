/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlStatement
import kotlin.concurrent.Volatile

private const val MAX_SQL_LENGTH = 16384

private val selectTemplates = SelectSqlTemplates()
private val updateTemplates = UpdateSqlTemplates()

// Custom quoting strings belong to the caller. Only retain built-in dialect configurations.
private val templateDialects = setOf(
    SqlDialect.Standard, SqlDialect.H2, SqlDialect.MySql, SqlDialect.PostgreSql,
    SqlDialect.SQLite, SqlDialect.Oracle, SqlDialect.SqlServer
)

/** Only Core can finish binding a named SELECT directly into a fresh, converted row. */
internal fun SqlStatement.renderWithDefaultContext(
    dialect: SqlDialect,
    values: Map<String, Any?>,
    deferNamedInputs: Boolean = false
): RenderedSql =
    when (this) {
        is SqlQuery.Select -> selectTemplates.render(this, dialect, values, deferNamedInputs)
        is SqlDmlStatement.Update -> updateTemplates.render(this, dialect, values)
        is SqlDmlStatement.Delete -> renderDelete(dialect, values)
        else -> toRenderedSql(SqlRenderContext(dialect, values))
    }

/**
 * Two hot entries cover alternating parent and child operations. SELECT can also
 * retain displaced shapes. Mutations use only the original two entries.
 */
internal abstract class BoundedSqlTemplates<S : SqlStatement>(private val historyCapacity: Int = 0) {
    /** Reject unsupported syntax before publishing a template to other callers. */
    protected abstract fun S.templateSnapshot(): S?

    @Volatile
    private var latest: SqlTemplate? = null

    @Volatile
    private var precedingTemplate: SqlTemplate? = null

    // Publish an immutable array only after a third cacheable SELECT. Hits never
    // promote entries, so readers need no locks, counters or allocation.
    @Volatile
    private var history: Array<SqlTemplate>? = null

    /**
     * Reuse the default Core renderer's output only after matching the complete statement.
     * The public syntax API, custom planners, lowerers, validators and DDL literal inlining
     * never enter this cache. Core resolves the dialect and applies codecs on every call.
     */
    fun render(
        query: S,
        dialect: SqlDialect,
        values: Map<String, Any?>,
        deferNamedInputs: Boolean = false
    ): RenderedSql {
        val previous = latest
        if (previous != null && previous.matches(query, dialect, values)) return previous.bind(values, deferNamedInputs)

        // Do not promote hits. Concurrent parent/child readers never need to write
        // either slot once warm. Each candidate is checked in full even during replacement.
        val preceding = precedingTemplate
        if (preceding != null && preceding.matches(query, dialect, values)) return preceding.bind(values, deferNamedInputs)
        if (historyCapacity > 0) {
            val older = findOlder(query, dialect, values)
            if (older != null) return older.bind(values, deferNamedInputs)
        }
        return renderMiss(query, dialect, values, previous)
    }

    /**
     * A planner hit returns the very same immutable query. Try identity first so
     * mixed workloads need no tree hash or scans of unrelated projection lists.
     * Equivalent fresh trees still qualify by full equality. Both paths enforce
     * the dialect and the current invocation's reserved placeholder names.
     */
    private fun findOlder(query: S, dialect: SqlDialect, values: Map<String, Any?>): SqlTemplate? {
        val entries = history ?: return null
        for (entry in entries) {
            if (entry.query === query && entry.matches(query, dialect, values)) return entry
        }
        // Skip identities already checked, including those rejected due to a reserved name.
        for (entry in entries) {
            if (entry.query !== query && entry.matches(query, dialect, values)) return entry
        }
        return null
    }

    /**
     * Copy only references to already frozen templates, newest first. A racing
     * publication can evict a useful entry but never mutate an in-flight lookup.
     */
    private fun remember(displaced: SqlTemplate) {
        val older = history
        history = if (older == null) arrayOf(displaced) else {
            Array(minOf(historyCapacity, older.size + 1)) { if (it == 0) displaced else older[it - 1] }
        }
    }

    /**
     * Keep snapshot creation and dialect rendering off the cache-hit path. A miss
     * has already read all named arguments, so return that snapshot instead of
     * asking Core to read the caller's map a second time.
     */
    private fun renderMiss(query: S, dialect: SqlDialect, values: Map<String, Any?>, previous: SqlTemplate?): RenderedSql {
        // Snapshot before binding. A user-supplied Map.get may edit the original AST.
        val snapshot = if (dialect in templateDialects) query.templateSnapshot() else null
        val source: SqlStatement = snapshot ?: query
        val rendered = source.toRenderedSql(SqlRenderContext(dialect, values))
        if (snapshot == null || !rendered.canShareLayout(values)) return rendered

        val template = SqlTemplate(snapshot, dialect, rendered)
        publish(template, previous)
        // The cold render already proved the logical binding order. Use this local
        // template even if another miss replaced the volatile head immediately.
        return if (rendered.parameters.isEmpty() && template.layout.parameterNames is UniqueParameterOrder) {
            template.layout
        } else rendered
    }

    /** Even an unused input name can force a generated placeholder to take a suffix. */
    private fun RenderedSql.canShareLayout(values: Map<String, Any?>): Boolean =
        sql.length <= MAX_SQL_LENGTH && (slotOccurrences.isEmpty() || !values.reservesSlotNames())

    /** Keep each published template immutable. A racing miss can only evict an older entry. */
    private fun publish(template: SqlTemplate, previous: SqlTemplate?) {
        if (historyCapacity > 0) precedingTemplate?.let { remember(it) }
        precedingTemplate = previous
        latest = template
    }
}

/**
 * Store syntax only. Never keep the rendered parameter map, wrapper or field descriptors.
 * Copy occurrence names before returning the cold render because a caller can own that list.
 */
private class SqlTemplate(
    val query: SqlStatement,
    private val dialect: SqlDialect,
    rendered: RenderedSql
) {
    // Drop every captured value before publishing. A slot-only statement needs no
    // ordinary binding map. Its immutable layout is the complete renderer result.
    private val keys = rendered.parameters.keys.toList()
    val layout = RenderedSql(
        sql = rendered.sql,
        parameterNames = rendered.snapshotUniqueParameterOrder(if (query is SqlQuery.Select) keys else null),
        listParameterOccurrences = if (rendered.listParameterOccurrences.isEmpty()) emptySet()
            else buildSet { addAll(rendered.listParameterOccurrences) },
        slotOccurrences = buildList { addAll(rendered.slotOccurrences) },
        parameterLayoutComplete = rendered.parameterLayoutComplete
    )

    /** Compare from the frozen side so nested lists use indexed equality, even for caller-owned lists. */
    fun matches(candidate: SqlStatement, current: SqlDialect, values: Map<String, Any?>): Boolean =
        dialect == current && query == candidate && (layout.slotOccurrences.isEmpty() || !values.reservesSlotNames())

    /**
     * A warm unambiguous SELECT can go straight to the Core conversion loop. Raw syntax
     * callers still receive all values, and mixed layouts retain ordinary binding.
     */
    fun bind(values: Map<String, Any?>, deferNamedInputs: Boolean): RenderedSql =
        if (keys.isEmpty() || (deferNamedInputs && layout.parameterNames is UniqueParameterOrder)) layout
        else layout.copy(parameters = keys.associateWith { values[it] })
}


/** Re-render when execution-local keys can collide with compiler-generated placeholders. */
private fun Map<String, Any?>.reservesSlotNames(): Boolean =
    isNotEmpty() && keys.any { it.startsWith("__kronos_bound_") }
