/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.sql

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.utils.StaticTypeInfo
import com.kotlinorm.utils.StaticTypeRef
import java.util.concurrent.Executors
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class OperandScopeTest {
    private val low = SqlParameter.SlotRef("departure", 2)
    private val high = SqlParameter.SlotRef("arrival", 9)
    private val left = Field("from_port", "fromPort")
    private val right = Field("to_port", "toPort")
    private val type = typeOf<String?>()
    private val info = StaticTypeInfo(StaticTypeRef("kotlin.String", true))

    private fun SqlSlotBindings.read(key: SqlParameter.SlotRef) =
        readUnique(key) { value, field, source, descriptor, element, elementInfo ->
            SqlSlotBinding(value, field, source, descriptor, element, elementInfo)
        }

    @Test
    fun replacingEitherOperandKeepsSiblingSourceAndDetachedValues() {
        val scope = SqlSlotBindings()
        scope.bindOperandValue(low, "Port A", left, type, info)
        scope.bindOperandValue(high, null, right, type, info)
        val copy = scope.detachedCopy()
        val imported = SqlSlotBindings().also { it.importSlots(scope) }
        val replacement = SqlSlotBinding(17L, null, typeOf<Long>())
        scope.replace(low, replacement)
        copy.replace(high, replacement)
        assertEquals(replacement, scope.read(low))
        assertEquals(replacement, copy.read(high))
        assertEquals(SqlSlotBinding(null, right, type, info), scope.read(high))
        assertSame(info, scope.read(high).sourceTypeInfo)
        assertEquals(SqlSlotBinding("Port A", left, type, info), copy.read(low))
        scope.clear()
        val retained = imported.binding(high, 0)
        imported.replace(high, replacement)
        assertEquals(SqlSlotBinding(null, right, type, info), retained)
        assertEquals(replacement, imported.read(high))
    }

    @Test
    fun repeatBeforeThirdSlotKeepsInsertionOrderAndIsolatedCopies() {
        val scope = SqlSlotBindings()
        scope.bindOperandValue(low, "A", left, type, info)
        scope.bindOperandValue(high, "B", right, type, info)
        scope.bind(high, SqlSlotBinding("C", right))
        val copy = scope.detachedCopy()
        val extra = scope.bindOperandValue(low, 7L, right, typeOf<Long>(), null)
        scope.replace(high, SqlSlotBinding(null, left))
        assertEquals(listOf(low, high, extra), scope.snapshot().keys.toList())
        assertEquals(SqlSlotBinding(7L, right, typeOf<Long>()), scope.read(extra))
        assertEquals(listOf(low, high), copy.snapshot().keys.toList())
        assertEquals(listOf<Any?>("B", "C"), copy.snapshot().getValue(high).map { it.value })
    }

    @Test
    fun sharedSlotKeysDoNotShareOperandsAcrossConcurrentScopes() {
        val workers = Executors.newFixedThreadPool(4)
        try {
            val results = (1..64).map { index ->
                workers.submit<List<Any?>> {
                    val scope = SqlSlotBindings()
                    scope.bindOperandValue(low, "start$index", left, type, info)
                    scope.bindOperandValue(high, "end$index".takeIf { index % 2 == 0 }, right, type, info)
                    val copy = scope.detachedCopy()
                    scope.clear()
                    listOf(copy.read(high).value, copy.read(low).value)
                }
            }
            results.forEachIndexed { position, result ->
                val index = position + 1
                assertEquals(listOf<Any?>("end$index".takeIf { index % 2 == 0 }, "start$index"), result.get())
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun namedImportPreservesNullSuffixAndPatchIsolation() {
        fun named(key: String) = SqlSelectItem.Expr(SqlExpr.Parameter(SqlParameter.Named(key)))
        val query = SqlQuery.Select(select = listOf(named("port"), named("port@4")))
        val values = SmallBindings<Any?>("port", null, "port@4", "C")
        val fields = SmallBindings("port", left, "port@4", right)
        val plan = SqlQueryPlan(query, values, fields)
        val writable = SelectBindings(null, values, fields, mapOf("port" to "A"))
        val target = writable.writableValues()
        val targetFields = writable.writableFields()
        val imported = plan.materializeSqlQuery(target, parameterFields = targetFields)
        assertEquals(query.copy(select = listOf(named("port@1"), named("port@5"))), imported)
        assertEquals(listOf("port", "port@4", "port@1", "port@5"), target.keys.toList())
        assertEquals(listOf<Any?>("A", "C", null, "C"), target.values.toList())
        assertSame(left, targetFields["port@1"])
        assertSame(right, targetFields["port@5"])
        assertSame(query, plan.materializeSqlQuery(mutableMapOf()))
    }
}
