/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.dsl.ProjectionFieldPair
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.exceptions.ConflictingResultColumnLabels
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProjectionDescriptorBoundaryTest : MysqlTestBase() {
    private fun constructorQuery() = SelectClause<SubqueryUser, KPojo, SubqueryUser>(
        SubqueryUser(), projectionType = typeOf<KPojo>(), nullableProjectionType = typeOf<KPojo?>()
    )

    /** Removing either type must leave the other descriptor under its own alias. */
    @Test
    fun compactAndOrdinaryPairsDropOnlyUntypedDeclarations() {
        val query = constructorQuery()
        for (leftType in listOf(typeOf<Int>(), null)) {
            for (rightType in listOf(typeOf<String?>(), null)) {
                val left = Field("city_id", "city", kType = leftType)
                val right = Field("city_name", "title", kType = rightType)
                val pair = ProjectionFieldPair("cityKey", left, "cityTitle", right)
                val expected = listOfNotNull(
                    leftType?.let { "cityKey" to it }, rightType?.let { "cityTitle" to it }
                )
                for (index in listOf(pair, linkedMapOf("cityKey" to left, "cityTitle" to right))) {
                    val result = query.resultColumns(index)
                    assertEquals(expected, result.entries.map { it.key to it.value.type })
                    assertEquals(expected.size, result.size)
                    assertEquals(leftType != null, result.containsKey("cityKey"))
                    assertEquals(rightType != null, result.containsKey("cityTitle"))
                    assertNull(result["missing"])
                    if (leftType != null) assertSame(left, result.getValue("cityKey").field)
                    if (rightType != null) assertSame(right, result.getValue("cityTitle").field)
                }
            }
        }
    }

    @Test
    fun caseFoldedAliasCollisionReportsCapturedNamesAfterRename() {
        val left = Field("city_id", "city", kType = typeOf<Int>())
        val right = Field("city_name", "title", kType = typeOf<String>())
        val columns = constructorQuery().resultColumns(ProjectionFieldPair("École", left, "école", right))
        left.name = "changed"
        right.name = "other"
        val error = assertFailsWith<ConflictingResultColumnLabels> {
            KronosAtomicQueryTask("SELECT 1, 2", targetType = typeOf<KPojo>(), resultColumns = columns)
        }
        assertEquals(listOf("École", "école"), error.labels)
    }

    /** The last default declaration decides whether the label has a type before overrides are merged. */
    @Test
    fun duplicateDefaultLabelsRespectUntypedLastDeclaration() {
        val old = Field("old_id", "key", kType = typeOf<Int>())
        val untyped = Field("new_id", "key")
        val original = Field("display_name", "label", kType = typeOf<String>())
        val replacement = Field("localized", "caption", kType = typeOf<String?>())
        val query = constructorQuery()
        val inputs = mapOf("label" to replacement)
        val dropped = query.resultColumns(inputs, listOf(old, original, untyped))
        assertEquals(listOf("label"), dropped.keys.toList())
        assertSame(replacement, dropped.getValue("label").field)
        val restored = query.resultColumns(inputs, listOf(untyped, original, old))
        assertEquals(listOf("key", "label"), restored.keys.toList())
        assertSame(old, restored.getValue("key").field)
        assertSame(replacement, restored.getValue("label").field)
    }

    private fun computed(label: String): SqlSelectItem.Expr {
        val value = SqlExpr.NumberLiteral("1")
        return SqlSelectItem.Expr(
            value, label, SqlSelectItemAliasMetadata(label, value, SqlSelectItemSourceScope.Selected)
        )
    }

    /** A wide mixed projection switches from label scans to an index during capture. */
    @Test
    fun duplicateComputedLabelsNeverDisplacePhysicalColumns() {
        val selection = PhysicalSelection()
        val id = Field("station_id", "station")
        assertFalse(selection.appendColumn(Field("blank", " ")))
        assertFalse(selection.appendColumn(Field("relation", "children", isColumn = false)))
        assertFalse(selection.append(SqlSelectItem.Expr(SqlExpr.NullLiteral)))
        assertFalse(selection.append(computed("unit").copy(alias = "other")))
        assertTrue(selection.append(computed("unit")))
        assertTrue(selection.appendColumn(id))
        val labels = (1..9).map { "factor$it" }
        for (label in labels) assertTrue(selection.append(computed(label)))
        assertFalse(selection.append(computed("factor3")))
        assertFalse(selection.append(computed("station")))
        assertFalse(selection.appendColumn(Field("other", "unit")))
        assertTrue(selection.append(computed("total")))
        selection.close()
        selection.close()
        assertFalse(selection.appendColumn(Field("late", "late")))
        assertEquals(listOf("unit", "station") + labels + "total", selection.items.map { it.metadata?.outputName })
        assertSame(id, selection.selectedFields().single())
        val recorded = selection.records()
        assertEquals(selection.items.size, recorded.size)
        assertSame(id, (recorded[1] as KTableForSelect.ProjectionItem.FieldItem).field)
        assertTrue(selection.matchesFields())
        id.columnName = "renamed"
        assertFalse(selection.matchesFields())
        assertFailsWith<IndexOutOfBoundsException> { selection.items[recorded.size] }
    }

    /** A retained set keeps its insertion hashes and iterator order, like a LinkedHashSet. */
    @Test
    fun pairSetHandlesEqualDeclarationsAndLaterFieldEdits() {
        val source = Field("station_id", "station")
        val target = Field("line_id", "line")
        val pair = ProjectionFieldPair("leftKey", source, "rightKey", target)
        val fields = pair.asFieldSet()
        assertTrue(pair.containsKey("leftKey"))
        assertTrue(pair.containsKey("rightKey"))
        assertFalse(pair.containsKey("line"))
        assertNull(pair["line"])
        assertEquals(2, fields.size)
        assertTrue(fields.contains(source.copy()))
        assertTrue(fields.contains(target.copy()))
        val ordinary = linkedSetOf(source, target)
        target.name = "newLine"
        assertEquals(ordinary.contains(target), fields.contains(target))
        assertEquals(ordinary.toList(), fields.toList())
        val repeated = ProjectionFieldPair("leftKey", source, "otherKey", source.copy())
        assertSame(source, repeated.asFieldSet().single())
    }
}
