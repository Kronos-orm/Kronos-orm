/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License")
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair

/** Cache repeated keyed writes, including automatic version increments and soft deletes. */
internal class UpdateSqlTemplates : BoundedSqlTemplates<SqlDmlStatement.Update>() {
    /**
     * A patch or policy can change the list of targets on every invocation. Freeze its
     * final order and require a complete match, including the predicate. Subqueries and
     * user functions go through the full renderer without publishing execution state.
     */
    override fun SqlDmlStatement.Update.templateSnapshot(): SqlDmlStatement.Update? {
        if (returning != null || setPairs.size !in 1..MAX_CACHED_ASSIGNMENTS) return null
        val targetTable = table.snapshot() ?: return null
        val condition = where?.snapshotPredicate() ?: return null
        val assignments = setPairs.map { pair ->
            val target = pair.target as? SqlAssignmentTarget.Column ?: return null
            val column = target.identifier.parts.singleOrNull()?.takeIf { it.isTemplateName() } ?: return null
            val value = pair.value.snapshotPredicate() ?: return null
            if (target.qualifier != null) return null
            if (target.identifier.isFrozenLabel(column) && value === pair.value) pair
            else SqlUpdateSetPair(SqlAssignmentTarget.Column(column.snapshotIdentifier()), value)
        }
        val frozen = SqlDmlStatement.Update(targetTable, IndexedSnapshot(assignments), condition)
        return frozen.takeIf { it == this }
    }
}

private const val MAX_CACHED_ASSIGNMENTS = 64
