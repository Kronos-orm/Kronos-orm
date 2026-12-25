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
import com.kotlinorm.enums.ValueStorage
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

internal data class SingleLabelRow(var label: String? = null) : KPojo

class SingleColumnPlanningTest : MysqlTestBase() {
    /** A fully typed physical source supplies storage, even when the generated target has a different type. */
    @Test
    fun sourceStorageReplacesGeneratedMetadata() {
        val query = SingleLabelRow().select()
        val source = Field("payload", "payload", kType = typeOf<List<String>>(), serializable = true)
        val column = query.resultColumns(mapOf("label" to source)).getValue("label")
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
