/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.QueryEvent
import com.kotlinorm.enums.ValueStorage
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.QueryTaskEvent
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import com.kotlinorm.wrappers.hasFixedResultLabels
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

internal data class SingleLabelRow(var label: String? = null) : KPojo

class SingleColumnPlanningTest : MysqlTestBase() {
    /**
     * Reusing a clause must produce separate SQL and stash objects even when the
     * requested type matches. An explicit descriptor belongs to just one call.
     */
    @Test
    fun directListKeepsItsDescriptorAndRebuildsMutableState() {
        val tasks = mutableListOf<KAtomicQueryTask>()
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override fun toList(task: KAtomicQueryTask): List<Any?> {
                tasks += task
                return listOf("Ada")
            }
        }
        val descriptor = StaticTypeInfo(StaticTypeRef("kotlin.String", false))
        val query = SubqueryUser().select { [it.name to "display"] }.cascade(false)
        assertEquals(listOf("Ada"), query.toList<String>(wrapper, descriptor))
        val first = tasks.single() as KronosAtomicQueryTask
        assertSame(descriptor, first.targetTypeInfo)
        val sql = first.sql
        first.sql = "SELECT rewritten"
        first.stash["private"] = true

        // The context overload must still route both planning and execution to this wrapper.
        assertEquals(listOf("Ada"), with(wrapper) { query.toList<String>(targetTypeInfo = null) })
        val second = tasks.last()
        assertNotSame(first, second)
        assertNotSame(first.stash, second.stash)
        assertEquals(sql, second.sql)
        assertEquals(typeOf<String>(), second.targetType)
        assertEquals(null, second.targetTypeInfo)
        assertEquals(first.resultColumns.keys, second.resultColumns.keys)
    }

    /**
     * Before events may change execution SQL. The wrapper and after event must
     * see that change, while a required empty result quotes the planned SQL.
     */
    @Test
    fun directCountKeepsEventOrderAndOriginalSqlForEmptyResults() {
        val events = mutableListOf<String>()
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override fun first(task: KAtomicQueryTask): Any? {
                events += "read:${task.sql}"
                return null
            }
        }
        val query = SubqueryUser().select { count().alias("total") }.cascade(false)
        val original = query.take(1).build(wrapper).atomicTask.sql
        val before: QueryTaskEvent = { task, source ->
            if (source === wrapper) {
                assertEquals(original, task.sql)
                events += "before:${task.targetType.isMarkedNullable}"
                (task as KronosAtomicQueryTask).sql = "SELECT rewritten"
            }
        }
        val after: QueryTaskEvent = { task, source ->
            if (source === wrapper) events += "after:${task.sql}"
        }
        QueryEvent.beforeQueryEvents += before
        QueryEvent.afterQueryEvents += after
        try {
            val missing = assertFailsWith<NoSuchElementException> { query.first<Long>(wrapper) }
            assertEquals("No result found for query: $original", missing.message)
            assertEquals(null, query.firstOrNull<Long>(wrapper))
            assertEquals(
                listOf(
                    "before:false", "read:SELECT rewritten", "after:SELECT rewritten",
                    "before:true", "read:SELECT rewritten", "after:SELECT rewritten"
                ),
                events
            )
        } finally {
            QueryEvent.beforeQueryEvents.remove(before)
            QueryEvent.afterQueryEvents.remove(after)
        }
    }

    /** A fully typed physical source supplies storage, even when the generated target has a different type. */
    @Test
    fun sourceStorageReplacesGeneratedMetadata() {
        val query = SingleLabelRow().select()
        val source = Field("payload", "payload", kType = typeOf<List<String>>(), serializable = true)
        val columns = query.resultColumns(mapOf("label" to source))
        val column = columns.getValue("label")
        // A later rename cannot redirect a cursor already bound to the SQL alias.
        source.name = "renamed"
        assertEquals(true, columns.hasFixedResultLabels())
        assertEquals(listOf("label"), columns.keys.toList())
        assertSame(column, columns["label"])
        assertSame(source, column.field)
        assertEquals(ValueStorage.SERIALIZED, column.storage)
        assertEquals(typeOf<List<String>>(), column.type)
    }

    /** An untyped source must not erase a target, and a second spelling remains visible for collision checks. */
    @Test
    fun missingTypeAndDifferentLabelKeepTarget() {
        val query = SingleLabelRow().select()
        val missing = Field("payload", "payload")
        val target = query.resultColumns(mapOf("label" to missing)).getValue("label")
        assertEquals(typeOf<String?>(), target.type)
        val typed = Field("payload", "payload", kType = typeOf<Int>())
        assertEquals(listOf("label", "LABEL"), query.resultColumns(mapOf("LABEL" to typed)).keys.toList())
    }

    /** Rebuilding a one-item plan must still bind an explicit alias and the current source table. */
    @Test
    fun oneFieldHonorsTheExplicitAlias() {
        val query = SubqueryUser().select { [it.name to "display"] }
        repeat(2) {
            val plan = query.toSqlQuery() as SqlQuery.Select
            val item = plan.select.single() as SqlSelectItem.Expr
            assertEquals("display", item.alias)
            assertEquals("display", item.metadata?.outputName)
        }
    }
}
