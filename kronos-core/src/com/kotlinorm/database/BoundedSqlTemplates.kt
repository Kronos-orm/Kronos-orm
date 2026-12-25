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

internal fun SqlStatement.renderWithDefaultContext(dialect: SqlDialect, values: Map<String, Any?>): RenderedSql =
    when (this) {
        is SqlQuery.Select -> selectTemplates.render(this, dialect, values)
        is SqlDmlStatement.Update -> updateTemplates.render(this, dialect, values)
        is SqlDmlStatement.Delete -> renderDelete(dialect, values)
        else -> toRenderedSql(SqlRenderContext(dialect, values))
    }

/** Two immutable templates keep alternating parent and child reads warm without a shared lock. */
internal abstract class BoundedSqlTemplates<S : SqlStatement> {
    /** Reject unsupported syntax before publishing a template to other callers. */
    protected abstract fun S.templateSnapshot(): S?

    @Volatile
    private var latest: SqlTemplate? = null

    @Volatile
    private var precedingTemplate: SqlTemplate? = null

    /**
     * Reuse the default Core renderer's output only after matching the complete statement.
     * The public syntax API, custom planners, lowerers, validators and DDL literal inlining
     * never enter this cache. Core resolves the dialect and applies codecs on every call.
     */
    fun render(query: S, dialect: SqlDialect, values: Map<String, Any?>): RenderedSql {
        val previous = latest
        if (previous != null && previous.matches(query, dialect, values)) return previous.bind(values)

        // Do not promote hits. Concurrent parent/child readers never need to write
        // either slot once warm. Each candidate is checked in full even during replacement.
        val preceding = precedingTemplate
        if (preceding != null && preceding.matches(query, dialect, values)) return preceding.bind(values)

        // Snapshot before binding. A user-supplied Map.get may edit the original AST.
        val snapshot = if (dialect in templateDialects) query.templateSnapshot() else null
        val source: SqlStatement = snapshot ?: query
        val rendered = source.toRenderedSql(SqlRenderContext(dialect, values))
        // Even an unused input name can force a generated placeholder to take a suffix.
        // Never publish that execution's layout for a different set of reserved names.
        if (snapshot != null && rendered.sql.length <= MAX_SQL_LENGTH &&
            (rendered.slotOccurrences.isEmpty() || !values.reservesSlotNames())
        ) {
            // A racing miss can evict a template, never change its parameter layout.
            precedingTemplate = previous
            latest = SqlTemplate(snapshot, dialect, rendered)
        }
        return rendered
    }
}

/**
 * Store syntax only. Never keep the rendered parameter map, wrapper or field descriptors.
 * Copy occurrence names before returning the cold render because a caller can own that list.
 */
private class SqlTemplate(
    private val query: SqlStatement,
    private val dialect: SqlDialect,
    rendered: RenderedSql
) {
    // Drop every captured value before publishing. A slot-only statement needs no
    // ordinary binding map. Its immutable layout is the complete renderer result.
    private val keys = rendered.parameters.keys.toList()
    private val layout = RenderedSql(
        sql = rendered.sql,
        parameterNames = if (query is SqlDmlStatement) rendered.snapshotWriteOrder()
            else buildList { addAll(rendered.parameterNames) },
        listParameterOccurrences = buildSet { addAll(rendered.listParameterOccurrences) },
        slotOccurrences = buildList { addAll(rendered.slotOccurrences) },
        parameterLayoutComplete = rendered.parameterLayoutComplete
    )

    /** Compare from the frozen side so nested lists use indexed equality, even for caller-owned lists. */
    fun matches(candidate: SqlStatement, current: SqlDialect, values: Map<String, Any?>): Boolean =
        dialect == current && query == candidate && (layout.slotOccurrences.isEmpty() || !values.reservesSlotNames())

    /** Read each distinct parameter once, in the order the syntax renderer discovered it. */
    fun bind(values: Map<String, Any?>): RenderedSql =
        if (keys.isEmpty()) layout else layout.copy(parameters = keys.associateWith { values[it] })
}


/** Re-render when execution-local keys can collide with compiler-generated placeholders. */
private fun Map<String, Any?>.reservesSlotNames(): Boolean =
    isNotEmpty() && keys.any { it.startsWith("__kronos_bound_") }
