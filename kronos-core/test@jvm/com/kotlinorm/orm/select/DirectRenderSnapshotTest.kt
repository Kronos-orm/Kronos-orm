/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.enums.DBType
import com.kotlinorm.functions.bindWhere
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** A dialect callback can reenter or edit a builder between planning and parameter conversion. */
class DirectRenderSnapshotTest : MysqlTestBase() {
    private val wrapper = SampleMysqlJdbcWrapper()
    private val slot = SqlParameter.SlotRef("render_id", 0)
    private val predicate = SqlExpr.Binary(
        snapshotColumn("reuse_parent", "id"), SqlBinaryOperator.Equal, SqlExpr.Parameter(slot)
    )

    private fun query(id: Int) = ReuseParent().select().cascade(false).bindWhere(predicate, "id", id, typeOf<Int>())

    /** Trigger only once even when the planner and the renderer both request the dialect. */
    private fun onDialect(action: () -> Unit) = object : SampleMysqlJdbcWrapper() {
        private var invoked = false

        override val dbType: DBType
            get() {
                if (!invoked) {
                    invoked = true
                    action()
                }
                return DBType.Mysql
            }
    }

    /** The nested build sees the edit. The interrupted outer build must finish with its old value. */
    @Test
    fun firstExposureDuringRenderDetachesTheBuilder() {
        val clause = query(3)
        val outer = clause.build(onDialect {
            clause.context.compiledSqlSlots.replace(slot, SqlSlotBinding(9, null))
            assertEquals(9, clause.build(wrapper).atomicTask.paramMap.values.single())
        })
        assertEquals(3, outer.atomicTask.paramMap.values.single())
        assertEquals(9, clause.build(wrapper).atomicTask.paramMap.values.single())
    }

    /** An already exposed object may be mutated without another call into the builder. */
    @Test
    fun earlierExposureRequiresAnEagerSnapshot() {
        val clause = query(4)
        val retained = clause.context.compiledSqlSlots
        val task = clause.build(onDialect { retained.replace(slot, SqlSlotBinding(8, null)) })
        assertEquals(4, task.atomicTask.paramMap.values.single())
        assertSame(retained, clause.context.compiledSqlSlots)
        assertEquals(8, clause.build(wrapper).atomicTask.paramMap.values.single())
    }

    /** Exported plans and prepared pagination values must not escape into subsequent builds. */
    @Test
    fun plansAndPreparedCountsOwnIndependentSlots() {
        val clause = query(7)
        val exported = requireNotNull(clause.toSqlQueryPlan(wrapper).compiledSqlSlots)
        exported.replace(slot, SqlSlotBinding(12, null))
        val count = clause.buildTotalCountTask(onDialect {
            clause.context.compiledSqlSlots.replace(slot, SqlSlotBinding(16, null))
        })
        assertEquals(7, count.atomicTask.paramMap.values.single())
        assertEquals(7, requireNotNull(count.preparedSqlSlots).binding(slot, 0).value)
        assertEquals(12, exported.binding(slot, 0).value)
        assertEquals(16, clause.build(wrapper).atomicTask.paramMap.values.single())
    }

    /** Repeatedly import a child that owns the same slot without polluting its parent. */
    @Test
    fun sortingByAChildDetachesBeforeImport() {
        val parent = query(3)
        val child = ReuseParent().select { it.id }.bindWhere(predicate, "id", 5, typeOf<Int>()).take(1)
        parent.context.orderByItems = listOf(SelectOrderItem.SelectableItem(child, SqlOrdering.Asc))
        repeat(2) {
            assertEquals(listOf<Any?>(3, 5), parent.build(wrapper).atomicTask.paramMap.values.toList())
        }
        parent.context.orderByItems = emptyList()
        assertEquals(3, parent.build(wrapper).atomicTask.paramMap.values.single())
    }

    /** A failure discards only that execution. A deliberate callback edit remains observable. */
    @Test
    fun exceptionDoesNotUndoAnEditOrKeepAnOldSnapshot() {
        val clause = query(3)
        assertFailsWith<IllegalStateException> {
            clause.build(onDialect {
                clause.context.compiledSqlSlots.replace(slot, SqlSlotBinding(11, null))
                error("dialect failed")
            })
        }
        assertEquals(11, clause.build(wrapper).atomicTask.paramMap.values.single())
    }
}
