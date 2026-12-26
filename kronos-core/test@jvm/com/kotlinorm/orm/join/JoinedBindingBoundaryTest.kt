/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.join

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.ToFilter
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class JoinedBindingBoundaryTest : MysqlTestBase() {
    private val user = SubqueryUser()
    private val order = SubqueryOrder()
    private val status = Field("status", "status", tableName = order.__tableName, kType = typeOf<Int>())
    private val key = SqlParameter.SlotRef("filter", 0)

    private fun bounds(lower: SqlExpr, upper: SqlExpr): SqlExpr {
        val column = SqlExpr.Column(order.__tableName, "status")
        return SqlExpr.Binary(
            SqlExpr.Binary(column, SqlBinaryOperator.GreaterThan, lower),
            SqlBinaryOperator.And,
            SqlExpr.Binary(column, SqlBinaryOperator.LessThan, upper)
        )
    }

    /** ON is evaluated first but imported after WHERE. Both kinds of parameter must rebase independently. */
    @Test
    fun retainedCallbackCannotOverwriteJoinedBindingsOrCount() {
        lateinit var retained: KTableForCondition<SubqueryUser>
        val on: ToFilter<SubqueryUser, Boolean?> = {
            retained = this
            val lower = bindParameter(status, 11, "cut")
            val upper = bindCompiledSlot("filter", 0, 12, status, typeOf<Int>(), null)
            addCondition(bounds(lower, upper))
            null
        }
        val state = tableJoinState(user, order).append(SqlJoinType.Inner, on)
        retained.parameterValues["cut"] = 99
        retained.compiledSqlSlots.clear()
        val query = JoinedSelectQuery<SubqueryUser, SubqueryUser, SubqueryUser>(
            state, typeOf<SubqueryUser>(), typeOf<SubqueryUser?>(), user
        ).cascade(false)
        val local = SqlSlotBindings().apply { bind(key, SqlSlotBinding(22, status)) }
        query.context.andWhere(
            bounds(SqlExpr.Parameter(SqlParameter.Named("cut")), SqlExpr.Parameter(key)),
            mapOf("cut" to 21), mapOf("cut" to status), local
        )
        val wrapper = SampleMysqlJdbcWrapper()
        val plan = query.toSqlQueryPlan(wrapper)
        assertEquals(listOf("cut@1", "cut"), plan.parameters.keys.toList())
        assertSame(status, plan.parameterFields["cut@1"])
        assertEquals(12, plan.compiledSqlSlots?.binding(key.copy(slotId = 1), 0)?.value)
        val first = query.build(wrapper).atomicTask
        query.context.patchValues["cut"] = 31
        val count = query.buildTotalCountTask(wrapper).atomicTask
        assertEquals(listOf<Any?>(11, 12, 21, 22), first.parsed().jdbcParamList.toList())
        assertEquals(listOf<Any?>(11, 12, 31, 22), count.parsed().jdbcParamList.toList())
        assertEquals(listOf("cut"), query.context.parameterValues.keys.toList())
    }

    @Test
    fun manualSuffixReservationsAndExposedMapsSurvivePageCopies() {
        fun context() = user.join(order) { a, b ->
            innerJoin { a.id == b.userId }.select()
        }.context
        val original = context()
        original.bindParameter("cut@7", null, status)
        original.bindParameter("cut", 1, status)
        original.parameterValues["cut@8"] = 8
        original.patchValues["cut"] = null
        original.setDatabase(order, "west")
        val page = context()
        val values = page.parameterValues
        val fields = page.parameterFields
        val patches = page.patchValues
        page.copyStateFrom(original)
        assertSame(values, page.parameterValues)
        assertSame(fields, page.parameterFields)
        assertSame(patches, page.patchValues)
        assertEquals("cut@9", page.bindParameter("cut", 9, status))
        assertEquals("cut@10", page.bindParameter("cut@7", 10, status))
        assertEquals("cut@9", original.bindParameter("cut", 19, status))
        assertEquals(9, values["cut@9"])
        assertEquals(19, original.parameterValues["cut@9"])
        assertSame(status, fields["cut@10"])
        assertEquals(mapOf<String, Any?>("cut" to null), patches)
        original.setDatabase(order, "east")
        assertEquals("west", page.databaseFor(order))
        page.copyStateFrom(context())
        assertEquals(emptyMap(), values)
        assertEquals(emptyMap(), fields)
        assertEquals(emptyMap(), patches)
    }

    @Test
    fun incompleteAndExhaustedJoinTreesRejectInvalidChanges() {
        val start = tableJoinState(user, order)
        assertFailsWith<IllegalStateException> { start.requireComplete() }
        val complete = start.append(SqlJoinType.Cross, null)
        assertSame(complete, complete.requireComplete())
        for ((type, name) in listOf(
            SqlJoinType.Left to "left", SqlJoinType.Right to "right", SqlJoinType.Full to "full",
            SqlJoinType.Cross to "cross", SqlJoinType.Inner to "inner", SqlJoinType.UnsafeCustom(emptyList()) to "custom"
        )) {
            val failure = assertFailsWith<IllegalStateException> { complete.append(type, null) }
            assertEquals("JOIN has no remaining source for ${name}Join().", failure.message)
        }
    }
}
