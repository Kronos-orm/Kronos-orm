/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.select

import com.kotlinorm.functions.SqlValueTypes
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.constructorArgumentType
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.orm.join.RequiredJoinedLabel
import com.kotlinorm.orm.join.SourceIdentityCustomer
import com.kotlinorm.orm.join.join
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testfixtures.entities.TestUser
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertSame

class ConstructorSelectTest : MysqlTestBase() {
    /** Exact scalar descriptors can be reused. Nullable, wrapped and generic results remain distinct. */
    @Test
    fun constructorArgumentTypesKeepLogicalIdentity() {
        // Previously compiled mappers and new concrete reads must share descriptors.
        assertSame(SqlValueTypes.int, constructorArgumentType<Int>())
        assertSame(SqlValueTypes.nullableInt, constructorArgumentType<Int?>())
        assertSame(SqlValueTypes.string, constructorArgumentType<String>())
        assertSame(SqlValueTypes.nullableString, constructorArgumentType<String?>())
        assertSame(SqlValueTypes.long, constructorArgumentType<Long>())
        assertSame(SqlValueTypes.nullableLong, constructorArgumentType<Long?>())
        assertEquals(typeOf<Int?>(), constructorArgumentType<Int?>())
        assertEquals(typeOf<String>(), constructorArgumentType<String>())
        assertEquals(typeOf<Long>(), constructorArgumentType<Long>())
        assertEquals(typeOf<Long?>(), constructorArgumentType<Long?>())
        assertEquals(typeOf<ConstructorKey>(), constructorArgumentType<ConstructorKey>())
        assertEquals(typeOf<ConstructorKey?>(), constructorArgumentType<ConstructorKey?>())
        assertEquals(typeOf<List<Int?>?>(), constructorArgumentType<List<Int?>?>())
        assertEquals(typeOf<Array<Long>>(), constructorArgumentType<Array<Long>>())
    }

    /** Reuse only the statement shape. Offset, sort direction and bindings follow this invocation. */
    @Test
    fun constructorPagesKeepCurrentBoundsAndOrder() {
        val wrapper = ConstructorWrapper()
        fun window(first: Int, end: Int, offset: Int) = ReuseParent()
            .select { ConstructorUser(it.id, it.name) }
            .where { it.id >= first && it.id < end }
            .orderByDesc { it.id }.skip(offset).take(100).build(wrapper).atomicTask

        val first = window(10, 200, 50)
        val second = window(300, 700, 0)
        assertEquals(listOf<Any?>(10, 200), first.paramMap.values.toList())
        assertEquals(listOf<Any?>(300, 700), second.paramMap.values.toList())
        val statement = first.statement as SqlQuery.Select
        assertEquals(SqlOrdering.Desc, statement.orderBy.single().ordering)
        assertEquals(pageLimit(100, 50), statement.limit)
        assertEquals(pageLimit(100, 0), (second.statement as SqlQuery.Select).limit)
        assertEquals(listOf(typeOf<Int>(), typeOf<String>()), first.resultColumns.values.map { it.type })

        // A forward seek over the same pair must discard both the offset and the second parameter.
        val seek = ReuseParent().select { ConstructorUser(it.id, it.name) }
            .where { it.id > 700 }.orderBy { it.id }.take(100).build(wrapper).atomicTask
        assertEquals(listOf<Any?>(700), seek.paramMap.values.toList())
        val forward = seek.statement as SqlQuery.Select
        assertEquals(SqlOrdering.Asc, forward.orderBy.single().ordering)
        assertEquals(pageLimit(100), forward.limit)
    }

    /**
     * The DTO is an ordinary immutable Kotlin class. Verify the real DSL's inferred
     * type, SQL width and row reads without relying on reflection or entity setters.
     * A null second argument is distinct from an absent row.
     */
    @Test
    fun constructorUsesOnlySelectedColumnsInArgumentOrder() {
        val wrapper = ConstructorWrapper()
        val query = TestUser().select { ConstructorUser(it.id, it.username) }
        val task = query.build(wrapper).atomicTask

        // Planning must not consume a row or add the source entity's other fields.
        assertTrue(wrapper.tasks.isEmpty())
        assertEquals(2, (task.statement as SqlQuery.Select).select.size)
        assertEquals(listOf(typeOf<Int?>(), typeOf<String?>()), task.resultColumns.values.map { it.type })
        val users: List<ConstructorUser> = query.toList(wrapper)
        assertEquals(listOf(ConstructorUser(7, "Ada"), ConstructorUser(8, null)), users)
        assertEquals(typeOf<ConstructorUser>(), wrapper.tasks.single().targetType)
    }

    /** COUNT has one BIGINT row even when the filtered interval matches no children. */
    @Test
    fun countReturnsZeroAsLongForAnEmptyInterval() {
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override fun first(task: KAtomicQueryTask): Any {
                assertEquals(typeOf<Long>(), task.targetType)
                val statement = task.statement as SqlQuery.Select
                assertEquals("childCount", (statement.select.single() as SqlSelectItem.Expr).alias)
                assertEquals(listOf<Any?>(17, 17), task.paramMap.values.toList())
                return 0L
            }
        }
        fun countRange(start: Int, end: Int) = ReuseChild().select { count().alias("childCount") }
            .where { it.parentId >= start && it.parentId < end }.cascade(false)
            .first<Long>(wrapper)
        assertEquals(0L, countRange(17, 17))
    }

    /**
     * Grouping must keep parentId in position one and the aggregate in position two.
     * Exercise the generated mapper with a count wider than Int and an empty result.
     */
    @Test
    fun groupedConstructorReadsBothArgumentsInOrder() {
        val wrapper = ConstructorWrapper()
        val query = ReuseChild().select { ConstructorCount(it.parentId, count() as Long) }
            .where { it.parentId >= 7 && it.parentId < 9 }
            .groupBy { it.parentId }.orderBy { it.parentId }
        val actual: List<ConstructorCount> = query.toList(wrapper)
        assertEquals(listOf(ConstructorCount(7, 4_000_000_000L), ConstructorCount(8, 4_000_000_001L)), actual)
        val statement = wrapper.tasks.single().statement as SqlQuery.Select
        assertEquals(2, statement.select.size)
        assertEquals(1, statement.groupBy?.items?.size)
        assertEquals(SqlOrdering.Asc, statement.orderBy.single().ordering)
        wrapper.empty = true
        assertTrue(query.toList(wrapper).isEmpty())
    }

    /** The predicate binds to the projection source and a first read opens one row. */
    @Test
    fun filteredConstructorPreservesBindingsAndPresence() {
        val wrapper = ConstructorWrapper()
        val query = TestUser().select { ConstructorUser(it.id, it.username) }.where { it.id == 7 }
        val first: ConstructorUser = query.first(wrapper)
        assertEquals(ConstructorUser(7, "Ada"), first)
        assertTrue(wrapper.tasks.single().paramMap.values.contains(7))
        wrapper.empty = true
        assertNull(query.firstOrNull(wrapper))
        assertFailsWith<NoSuchElementException> { query.first(wrapper) }
    }

    /**
     * A LEFT JOIN can supply SQL NULL for a non-null Kotlin source column. Check
     * both the original physical column identity and the nullable read type. The
     * constructor wrapper must stay a JoinResult after binding WHERE and ORDER BY.
     */
    @Test
    fun joinedConstructorKeepsSourcesAndNullableRightHandValues() {
        val wrapper = ConstructorWrapper()
        val query = SourceIdentityCustomer().join(RequiredJoinedLabel(0, "")) { customer, label ->
            leftJoin { customer.id == label.id }
                .select { ConstructorUser(customer.id, label.name) }
                .where { customer.id == 7 }
                .orderByDesc { customer.id }
        }

        // A missing match still creates a DTO. ConstructorRow verifies each nullable KType.
        val users: List<ConstructorUser> = query.toList(wrapper)
        assertEquals(listOf(ConstructorUser(7, "Ada"), ConstructorUser(8, null)), users)
        val task = wrapper.tasks.single()
        assertEquals(typeOf<ConstructorUser>(), task.targetType)
        assertTrue(task.paramMap.values.contains(7))

        // Resolve the projection against its two different sources in argument order.
        val sql = task.statement as SqlQuery.Select
        assertEquals(SqlJoinType.Left, (sql.from.single() as SqlTable.Join).joinType)
        val columns = sql.select.map { (it as SqlSelectItem.Expr).expr as SqlExpr.Column }
        assertEquals(listOf("source_identity_customer", "source_identity_required_joined_label"), columns.map { it.tableName })
        assertEquals(listOf("id", "required_label"), columns.map { it.columnName })
        assertEquals(SqlOrdering.Desc, sql.orderBy.single().ordering)
    }

    /** The shared first-result path preserves the constructor query's ascending order. */
    @Test
    fun constructorOrderingAndFirstResultUseTheSamePlanner() {
        val wrapper = ConstructorWrapper()
        val query = TestUser().select { ConstructorUser(it.id, it.username) }.orderBy { it.id }
        assertEquals(ConstructorUser(7, "Ada"), query.first(wrapper))
        val plan = wrapper.tasks.single().statement as SqlQuery.Select
        assertEquals(SqlOrdering.Asc, plan.orderBy.single().ordering)
    }

    /** Unsupported wrappers must never silently materialize an entity in place of a DTO. */
    @Test
    fun constructorRequiresRowMappingSupport() {
        val query = TestUser().select { ConstructorUser(it.id, it.username) }
        assertFailsWith<UnsupportedOperationException> { query.toList(SampleMysqlJdbcWrapper()) }
    }
}

@JvmInline
private value class ConstructorKey(val id: Int)

private data class ConstructorCount(val parentId: Int, val childCount: Long)
private data class ConstructorUser(val id: Int?, val name: String?)

private class ConstructorWrapper : SampleMysqlJdbcWrapper(), KronosRowMappingDataSourceWrapper {
    val tasks = mutableListOf<KAtomicQueryTask>()
    var empty = false

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> {
        tasks += task
        // Forwarding the generated function is safe. A user decorator may retain
        // a row and must therefore never retain the generated mapper's privileges.
        assertTrue(mapper.isCompiledConstructorMapper())
        val decorated: (KronosRow) -> T = { mapper(it) }
        assertFalse(decorated.isCompiledConstructorMapper())
        if (empty) return emptyList()
        val grouped = task.targetType == typeOf<ConstructorCount>()
        return listOf(mapper(ConstructorRow(0, grouped)), mapper(ConstructorRow(1, grouped)))
    }

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> {
        tasks += task
        return if (empty) KronosRowFirstResult.Empty else KronosRowFirstResult.Present(mapper(ConstructorRow(0)))
    }
}

private class ConstructorRow(override val rowNumber: Int, private val grouped: Boolean = false) : KronosRow() {
    private var nextPosition = 1

    /**
     * Require positional access in expression order. Each position must use the
     * original nullable type and must be consumed only once per constructor.
     */
    override fun get(position: Int, targetType: KType): Any? {
        assertEquals(nextPosition++, position)
        if (grouped) {
            assertEquals(if (position == 1) typeOf<Int>() else typeOf<Long>(), targetType)
            return when (position) {
                1 -> 7 + rowNumber
                2 -> 4_000_000_000L + rowNumber
                else -> error("Unexpected group position $position")
            }
        }
        return when (position) {
            1 -> {
                assertEquals(typeOf<Int?>(), targetType)
                7 + rowNumber
            }
            2 -> {
                // Reading a nullable field must not skip construction for the second row.
                assertEquals(typeOf<String?>(), targetType)
                if (rowNumber == 0) "Ada" else null
            }
            else -> error("Unexpected position $position")
        }
    }

    override fun get(label: String, targetType: KType): Nothing = error("Unexpected label $label")
}
