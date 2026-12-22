/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InsertParametersTest : MysqlTestBase() {
    /**
     * Building positional bindings from scalar names should never need an editable view.
     * Refuse traversal of the shared lookup so this catches a return to copying all entries.
     */
    @Test
    fun normalJdbcBindingOnlyLooksUpNamedPositions() {
        val slots = object : Map<String, Int> by mapOf("id" to 0, "amount" to 1) {
            override val entries: Set<Map.Entry<String, Int>> get() = error("Unexpected parameter expansion")
        }
        val params = InsertParameters(slots, arrayOf(4, null))
        val task = KronosAtomicActionTask("INSERT INTO ledger VALUES (:id, :amount)", params)
        assertTrue("amount" in params)
        assertEquals(null, params["amount"])
        val parsed = task.parsed()
        assertEquals(listOf("id", "amount"), parsed.jdbcParameterNames)
        assertEquals(listOf<Any?>(4, null), parsed.jdbcParamList.toList())
    }

    /** SQL NULL remains distinguishable from an absent name before and after inspecting entries. */
    @Test
    fun nullBindingsSurviveInspection() {
        val parameters = TestUser(username = "alice", score = null).insert().build().component2()
        assertTrue("score" in parameters)
        assertFalse("id" in parameters)
        assertEquals(null, parameters["score"])
        val snapshot = parameters.toMap()
        assertTrue("score" in parameters)
        assertFalse("id" in parameters)
        assertEquals(null, parameters["score"])
        assertEquals(snapshot, parameters)
        assertEquals(snapshot.hashCode(), parameters.hashCode())
    }

    /**
     * A hook may edit a task after SQL parsing and before positional values are requested.
     * The JDBC value array is still lazy, and a second build must retain the original input.
     */
    @Test
    fun editsAffectOnlyTheCurrentTaskUntilJdbcValuesAreRead() {
        val clause = TestUser(id = 42, username = "original").insert()
        val task = clause.build().component3().single()
        val parsed = task.parsed()
        val names = parsed.jdbcParameterNames
        val params = task.paramMap as MutableMap<String, Any?>
        assertEquals("original", params.put("username", "updated"))
        assertEquals("updated", parsed.jdbcParamList[names.indexOf("username")])
        params["username"] = "later"
        assertEquals("updated", parsed.jdbcParamList[names.indexOf("username")])
        assertEquals("original", clause.build().component2()["username"])
    }

    /**
     * Mutable views, iterator edits and reinsertion must agree with a LinkedHashMap.
     * Changing one row cannot change the shared name lookup used by another execution.
     */
    @Test
    fun collectionViewsStayLiveAcrossStructuralEdits() {
        val clause = TestUser(id = 5, username = "alice", score = 9).insert()
        val params = clause.build().component2() as MutableMap<String, Any?>
        val other = clause.build().component2()
        val keys = params.keys
        val values = params.values
        val order = keys.toList()
        val iterator = params.entries.iterator()
        val first = iterator.next()
        val name = first.key
        val old = first.setValue("edited")
        assertTrue("edited" in values)
        iterator.remove()
        assertFalse(name in params)
        params[name] = old
        assertEquals(order.drop(1) + name, keys.toList())
        assertEquals(order, other.keys.toList())
        assertEquals(old, other[name])
        values.clear()
        assertTrue(params.isEmpty())
        assertTrue(keys.isEmpty())
        assertEquals(order.size, other.size)
    }

    /** Two physical columns sharing a parameter bind twice but expose one mutable map entry. */
    @Test
    fun repeatedNamesKeepAllJdbcPositions() {
        val wrapper = SampleMysqlJdbcWrapper()
        val fields = listOf(Field("debit", "amount"), Field("credit", "amount"))
        val template = insertTemplate(wrapper, "ledger", fields)
        val task = template.bind(wrapper, mapOf("amount" to 17), emptyMap(), fields, null)
        assertEquals(1, task.paramMap.size)
        assertEquals(17, task.paramMap["amount"])
        val parsed = task.parsed()
        assertEquals(listOf("amount", "amount"), parsed.jdbcParameterNames)
        assertEquals(listOf<Any?>(17, 17), parsed.jdbcParamList.toList())
    }
}
