/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class StaticPhysicalSelectionTest : MysqlTestBase() {
    /**
     * A repeated source column must bind twice in descriptor order. A duplicate
     * alias forces the normal label allocator to take over, keeping earlier items
     * visible and assigning each alias its own copy of the field metadata.
     */
    @Test
    fun duplicateLabelsPreserveTheRecordedPrefix() {
        val source = SubqueryUser()
        val scope = KTableForSelect<SubqueryUser>(source.select().context.sourceBinding)
        val capture = PhysicalSelection()
        scope.physicalSelection = capture
        val first = physicalColumn("key", "id")
        scope.addCompiledColumn(source, "id", "key", "first", 2L, first)
        assertSame(first, capture.items.single())
        scope.addCompiledColumn(source, "id", "key", "second", 2L, first)
        assertNull(scope.physicalSelection)
        assertEquals(listOf("key", "key"), scope.fields.map { it.name })
        assertNotSame(scope.fields[0], scope.fields[1])
        assertEquals("id", source.__columns.first { it.columnName == "id" }.name)
    }

    /**
     * Equal strings alone do not make a caller-owned identifier immutable. If
     * only the second item's source is mutable, keep the first static item but
     * obtain the second one from the live field rather than retaining the list.
     */
    @Test
    fun aMutableSourceLabelCannotEscapeIntoTheProjection() {
        val source = SubqueryUser()
        val scope = KTableForSelect<SubqueryUser>(source.select().context.sourceBinding)
        val capture = PhysicalSelection()
        scope.physicalSelection = capture
        val key = physicalColumn("key", "id")
        val label = physicalColumn("title", "name")
        val parts = mutableListOf("name")
        val metadata = requireNotNull(label.metadata)
        val origin = requireNotNull(metadata.source).copy(identifier = SqlIdentifier(parts))
        val invalid = label.copy(metadata = metadata.copy(source = origin))
        scope.addCompiledColumn(source, "id", "key", "first", 2L, key)
        scope.addCompiledColumn(source, "name", "title", "second", 2L, invalid)
        parts[0] = "altered"
        assertSame(key, capture.items[0])
        assertNotSame(invalid, capture.items[1])
        assertEquals("name", capture.items[1].metadata?.source?.identifier?.last)
        assertEquals("name", (capture.items[1].expr as SqlExpr.Column).columnName)
    }
}
