/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.statement.SqlDmlStatement

private val deleteTemplates = DeleteSqlTemplates()

/** Keep physical DELETE templates separate so writes never evict repeated SELECTs. */
internal fun SqlDmlStatement.Delete.renderDelete(dialect: SqlDialect, values: Map<String, Any?>): RenderedSql =
    deleteTemplates.render(this, dialect, values)

/** Reuse only bounded predicates whose complete SQL structure can be frozen without retaining values. */
internal class DeleteSqlTemplates : BoundedSqlTemplates<SqlDmlStatement.Delete>() {
    /**
     * Exclude unrestricted deletes, RETURNING and predicates requiring general rendering.
     * Rebuild both operands before comparison so mutable aliases, identifiers or future syntax
     * extensions can never silently disappear from a cached mutation.
     */
    override fun SqlDmlStatement.Delete.templateSnapshot(): SqlDmlStatement.Delete? {
        if (returning != null) return null
        val target = table.snapshot() ?: return null
        val predicate = where?.snapshotPredicate() ?: return null
        return SqlDmlStatement.Delete(target, predicate).takeIf { it == this }
    }
}
