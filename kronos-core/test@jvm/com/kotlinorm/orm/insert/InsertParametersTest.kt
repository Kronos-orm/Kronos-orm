/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InsertParametersTest : MysqlTestBase() {
    /** Inject a lookup that rejects unnecessary iteration or reads into the actual slot layout. */
    private fun testParameters(positions: Map<String, Int>, row: Array<Any?>, order: List<String>): InsertParameters {
        val wrapper = SampleMysqlJdbcWrapper()
        val fields = order.map { Field(it, it) }
        val task = insertTemplate(wrapper, "ledger", fields).bind(wrapper, emptyMap(), emptyMap(), fields, null)
        val statement = (task.paramMap as InsertParameters).layout.statement
        return InsertParameters(InsertSlotLayout(statement, positions, order), row)
    }


    /**
     * Building positional bindings from scalar names should never need an editable view.
     * Refuse traversal of the shared lookup so this catches a return to copying all entries.
     */
    @Test
    fun normalJdbcBindingOnlyLooksUpNamedPositions() {
        val slots = object : Map<String, Int> by mapOf("id" to 0, "amount" to 1) {
            override val entries: Set<Map.Entry<String, Int>> get() = error("Unexpected parameter expansion")
        }
        val sql = "INSERT INTO ledger VALUES (:id, :amount)"
        val params = testParameters(slots, arrayOf(4, null), NamedParameterUtils.parameterNames(sql).ordered)
        val task = KronosAtomicActionTask(sql, params)
        assertTrue("amount" in params)
        assertEquals(null, params["amount"])
        val parsed = task.parsed()
        assertEquals(listOf("id", "amount"), parsed.jdbcParameterNames)
        assertEquals(listOf<Any?>(4, null), parsed.jdbcParamList.toList())
    }

    /**
     * A cold template can share its frozen order across rows, including a nullable column.
     * Mutable JDBC arrays must remain private to each parse and must not edit the task.
     */
    @Test
    fun alignedJdbcOrderSkipsNamedLookupsAndCopiesValues() {
        val sql = "INSERT INTO ledger VALUES (:id, :amount)"
        val positions = object : Map<String, Int> by mapOf("id" to 0, "amount" to 1) {
            override fun get(key: String): Int? = error("Unnecessary lookup of $key")
        }
        val params = testParameters(positions, arrayOf(4, null), NamedParameterUtils.parameterNames(sql).ordered)
        val task = KronosAtomicActionTask(sql, params)
        // A driver adapter can replace a slot in its private binding array.
        val first = task.parsed().jdbcParamList
        assertEquals(listOf<Any?>(4, null), first.toList())
        first[0] = 42
        assertEquals(listOf<Any?>(4, null), task.parsed().jdbcParamList.toList())
    }

    /**
     * A hook can replace the SQL without changing its placeholder count. The map must
     * then supply values in the new order, including repeated names and SQL NULL.
     */
    @Test
    fun alteredSqlAndEditableViewsInvalidateOrderedBindings() {
        val wrapper = SampleMysqlJdbcWrapper()
        val fields = listOf(Field("id", "id"), Field("amount", "amount"))
        val task = insertTemplate(wrapper, "editable_ledger", fields)
            .bind(wrapper, mapOf("id" to 4, "amount" to null), emptyMap(), fields, null)
        val parameters = task.paramMap as InsertParameters
        val original = task.sql
        val names = NamedParameterUtils.parameterNames(original).ordered
        assertEquals(listOf<Any?>(4, null), parameters.copyValuesInOrder(names)?.toList())

        // Changing only the public parser metadata must not preserve the frozen order.
        val reversed = task.parsed()
        reversed.parameterNames.reverse()
        assertEquals(listOf<Any?>(null, 4), reversed.jdbcParamList.toList())

        // A same-width repeated parameter must still be expanded at both positions.
        task.sql = "INSERT INTO editable_ledger VALUES (:amount, :id)"
        assertEquals(listOf<Any?>(null, 4), task.parsed().jdbcParamList.toList())
        task.sql = "INSERT INTO editable_ledger VALUES (:id, :id)"
        assertEquals(listOf<Any?>(4, 4), task.parsed().jdbcParamList.toList())

        // Restoring the original layout cannot revive stale values after an edit.
        task.sql = original
        val parsed = task.parsed()
        parameters["amount"] = 29
        assertNull(parameters.copyValuesInOrder(names))
        assertEquals(listOf<Any?>(4, 29), parsed.jdbcParamList.toList())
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

    /**
     * A replacement SQL statement can refer to a different key at the same index.
     * Verify that missing parameters are looked up by name and that editing the
     * task after parsing never mutates the next row bound to the same template.
     */
    @Test
    fun replacementKeyAndLiveEntryEditsAreLocalToEachRow() {
        val clause = TestUser(id = 8, username = "original").insert()
        val task = clause.build().component3().single()
        val params = task.paramMap as InsertParameters
        task.sql = task.sql.replace(":username", ":replacement")
        val parsed = task.parsed()
        val slot = parsed.jdbcParameterNames.indexOf("replacement")
        assertTrue(slot >= 0)
        assertNull(params.copyValuesInOrder(NamedParameterUtils.parameterNames(task.sql).ordered))

        // Edit through both direct access and the live entry after parsing, before binding.
        params["replacement"] = "first"
        params.entries.single { it.key == "replacement" }.setValue("second")
        assertEquals("second", parsed.jdbcParamList[slot])
        val next = clause.build().component2()
        assertEquals("original", next["username"])
        assertFalse("replacement" in next)
    }

    /**
     * Two concurrent read-only observers must obtain views backed by one ordered map.
     * Mutate only after joining both readers so the test does not require concurrent
     * modification semantics from a mutable parameter map.
     */
    @Test
    fun concurrentInspectionPublishesOneLiveView() {
        val order = listOf("id", "amount")
        val params = testParameters(mapOf("id" to 0, "amount" to 1), arrayOf(1, null), order)
        val start = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val observers = List(2) {
                pool.submit<MutableSet<MutableMap.MutableEntry<String, Any?>>> {
                    start.await(10, TimeUnit.SECONDS)
                    params.entries
                }
            }
            // Both readers have finished before a hook changes the first view.
            val views = observers.map { it.get(15, TimeUnit.SECONDS) }
            views.first().first().setValue(9)
            assertEquals(9, views.last().first().value)
            assertEquals(9, params["id"])
            assertEquals(order, params.keys.toList())
            assertNull(params.copyValuesInOrder(order))
        } finally {
            pool.shutdownNow()
        }
    }
}
