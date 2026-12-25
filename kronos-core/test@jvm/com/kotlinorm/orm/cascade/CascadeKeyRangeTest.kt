/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.cascade

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.beans.task.KronosQueryTask
import com.kotlinorm.beans.task.QueryEvent
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.QueryTaskEvent
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Table("range_parent")
internal class RangeParent(
    @PrimaryKey var id: Int? = null,
    @Cascade(["id"], ["parentId"]) var children: List<RangeChild>? = null
) : KPojo

@Table("range_child")
internal class RangeChild(
    @PrimaryKey var id: Int = 0,
    var parentId: Int = 0
) : KPojo

class CascadeKeyRangeTest : MysqlTestBase() {
    private class Recorder(
        val parents: List<RangeParent>,
        val children: List<RangeChild> = emptyList(),
        override val dbType: DBType = DBType.Mysql
    ) : SampleMysqlJdbcWrapper() {
        val tasks = mutableListOf<KAtomicQueryTask>()

        override fun toList(task: KAtomicQueryTask): List<Any?> {
            tasks.add(task)
            return if (tasks.size == 1) parents else children
        }

        fun load(): KAtomicQueryTask {
            RangeParent().select().cascade { [RangeParent::children] }.toList<RangeParent>(this)
            assertEquals(2, tasks.size)
            return tasks.last()
        }
    }

    /** Compare the generated AST, JDBC binding order and object graph for a dense page. */
    @Test
    fun consecutiveKeysUseOnlyTheInclusiveEndpoints() {
        val parents = (-2..2).map { RangeParent(it) }
        val children = listOf(RangeChild(9, 2), RangeChild(7, -2), RangeChild(1, 2))
        val task = Recorder(parents, children).load()
        assertIs<SqlExpr.Between>(assertIs<SqlQuery.Select>(task.statement).where)
        assertTrue(task.parsed().jdbcSql.endsWith("BETWEEN ? AND ?"))
        assertEquals(listOf<Any?>(-2, 2), task.parsed().jdbcParamList.toList())
        assertEquals(listOf(children[1]), parents.first().children)
        assertTrue(parents[2].children!!.isEmpty())
        assertEquals(listOf(children[0], children[2]), parents.last().children)
    }

    /** Check both integer boundaries and the smallest range that removes a placeholder. */
    @Test
    fun inclusiveUpperBoundDoesNotOverflow() {
        for (start in listOf(Int.MIN_VALUE, Int.MAX_VALUE - 2)) {
            val task = Recorder(List(3) { RangeParent(start + it) }).load()
            assertEquals(listOf<Any?>(start, start + 2), task.parsed().jdbcParamList.toList())
            assertTrue(task.sql.contains(" BETWEEN "))
        }
    }

    /** The outer dispatch must not infer a range from the first and last keys alone. */
    @Test
    fun incompleteAndNonAscendingPagesKeepMembership() {
        for (ids in listOf(
            listOf(1, 2), listOf(1, 2, 4), listOf(1, 2, 2, 3), listOf(3, 2, 1),
            listOf(1, null, 2, 3), listOf(Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE + 1)
        )) {
            val task = Recorder(ids.map { RangeParent(it) }).load()
            assertIs<SqlExpr.In>(assertIs<SqlQuery.Select>(task.statement).where)
            assertEquals(ids.filterNotNull().distinct(), task.parsed().jdbcParamList.toList())
        }
        val other = Recorder(List(5) { RangeParent(it) }, dbType = DBType.Postgres).load()
        assertTrue(other.sql.contains(" IN ("))
    }

    /** A non-monotone codec must still see every value once, including the interior key. */
    @Test
    fun customBindingsKeepMembershipAndNeverReencode() {
        val seen = mutableListOf<Int>()
        val registration = Kronos.registerValueCodec(valueCodec(
            supports = { value, context ->
                value is Int && context.direction == ValueCodecDirection.ENCODE &&
                    context.field?.tableName == "range_child" && context.field?.name == "parentId"
            },
            convert = { value, _ ->
                seen.add(value as Int)
                if (value == 2) 99 else value
            }
        ))
        try {
            val task = Recorder(List(3) { RangeParent(it + 1) }).load()
            assertTrue(task.sql.contains(" IN ("))
            assertEquals(listOf(1, 2, 3), seen)
            assertEquals(listOf<Any?>(1, 99, 3), task.parsed().jdbcParamList.toList())
        } finally {
            registration.close()
        }
    }

    /** A routing or tenant hook must observe the original child statement and complete bindings. */
    @Test
    fun registeredQueryHookRetainsTheOriginalChildPlan() {
        val seen = mutableListOf<KAtomicQueryTask>()
        val event: QueryTaskEvent = { task, _ -> seen.add(task) }
        QueryEvent.beforeQueryEvents.add(event)
        try {
            val child = Recorder(List(4) { RangeParent(it) }).load()
            assertEquals(2, seen.size)
            assertSame(child, seen.last())
            assertTrue(child.sql.contains(" IN ("))
            assertEquals(4, child.paramMap.size)
        } finally {
            QueryEvent.beforeQueryEvents.remove(event)
        }
    }

    /** Exercise physical storage, routing, additional predicates and already-converted parameters independently. */
    @Test
    fun uncertainMetadataAndModifiedBindingsKeepTheOriginalTask() {
        val keys = listOf(6, 7, 8)
        val wrapper = SampleMysqlJdbcWrapper()
        val field = RangeChild().__columns.single { it.name == "parentId" }
        val select = RangeChild().select().cascade(false)
        select.context.andWhereIn(field.columnName, field.name, keys)
        val original = select.build(wrapper)
        for (other in listOf(
            field.copy(type = KColumnType.VARCHAR), field.copy(type = KColumnType.DECIMAL),
            field.copy(kType = typeOf<Long>()), field.copy(kType = typeOf<Int?>()),
            field.copy(serializable = true), field.copy(tableName = "another_tenant")
        )) {
            assertSame(original, original.compactCascadeRange(wrapper, other, keys))
        }
        val task: KronosAtomicQueryTask = original.atomicTask
        val values = task.paramMap.toMutableMap()
        values[values.keys.elementAt(1)] = 7L
        val converted = KronosQueryTask(task.copy(paramMap = values))
        assertSame(converted, converted.compactCascadeRange(wrapper, field, keys))

        // Model an additional tenant or soft-delete guard. It must not be dropped.
        select.context.andWhere(SqlExpr.BooleanLiteral(true))
        val guarded = select.build(wrapper)
        assertSame(guarded, guarded.compactCascadeRange(wrapper, field, keys))
    }
}
