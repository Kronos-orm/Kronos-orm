/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.functions.bindOrder
import com.kotlinorm.functions.bindWhere
import com.kotlinorm.functions.compiledColumnOperand
import com.kotlinorm.functions.compiledColumnPairFilter
import com.kotlinorm.functions.compiledProjectField
import com.kotlinorm.functions.compiledSortColumn
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSort
import com.kotlinorm.utils.registerKPojo
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class DirectSortRow(var id: Int = 0) : KPojo

/** Compare the direct FIR inputs with the original callback recorders at the same call sites. */
class DirectPhysicalSelectTest : MysqlTestBase() {
    private val wrapper = SampleMysqlJdbcWrapper()
    private val intType = typeOf<Int>()

    private val projection = physicalColumn("name", "name")
    private val id = snapshotColumn("reuse_parent", "id")
    private val order = SqlOrderingItem(snapshotColumn(null, "id"), SqlOrdering.Asc)

    private fun ReuseParent.scalar() =
        selectGeneratedProjection<ReuseParent, ReuseParent, ReuseParent>("name", projection)

    /** Model the immutable identifier and slot emitted for a typed comparison. */
    private fun comparison(site: String, operator: SqlBinaryOperator = SqlBinaryOperator.Equal) =
        SqlExpr.Binary(id, operator, SqlExpr.Parameter(SqlParameter.SlotRef(site, 0)))

    /**
     * Compare a complete single-column range, including its ORDER BY, slot values and descriptors.
     * Use a real callback body for the reference so the test cannot be folded into the direct path.
     * Building a second task must not mutate the first plan's bindings.
     */
    @Test
    fun directRangeMatchesCallbackAndOwnsItsSnapshot() {
        val entity = ReuseParent()
        val range = SqlExpr.Binary(
            comparison("low", SqlBinaryOperator.GreaterThanEqual),
            SqlBinaryOperator.And,
            comparison("high", SqlBinaryOperator.LessThan)
        )
        val direct = entity.scalar().bindWhere(range, "id", 3, intType, "id", 7).bindOrder(order, "id")
        // Supply callbacks as variables so the ordinary public DSL records each clause.
        val record: ToSelect<ReuseParent, Any?> = { compiledProjectField(this, it, "name", "read_name") }
        val bounds: ToFilter<ReuseParent, Boolean?> = {
            compiledColumnPairFilter(
                this, "bounds", SqlBinaryOperator.And, it,
                compiledColumnOperand("low", SqlBinaryOperator.GreaterThanEqual, "id", 3), intType,
                compiledColumnOperand("high", SqlBinaryOperator.LessThan, "id", 7)
            )
        }
        val sort: ToSort<ReuseParent, Any?> = { compiledSortColumn(this, it, "id", "asc", "sort_id", 1L) }
        val reference = entity.select(record).where(bounds).orderBy(sort)
        val actual = direct.toSqlQueryPlan(wrapper)
        val expected = reference.toSqlQueryPlan(wrapper)
        assertEquals(expected.query, actual.query)
        val slots = requireNotNull(actual.compiledSqlSlots)
        assertEquals(expected.compiledSqlSlots?.snapshot(), slots.snapshot())
        assertNotSame(direct.context.compiledSqlSlots, slots)
        val low = SqlParameter.SlotRef("low", 0)
        direct.context.compiledSqlSlots.replace(low, SqlSlotBinding(11, null))
        assertEquals(3, slots.binding(low, 0).value)
    }

    /** Repeated conditions and an escaped scope must keep their respective slots and values. */
    @Test
    fun exposedSlotScopeIsPreservedOnRepeatedReads() {
        val query = ReuseParent().scalar()
        val exposed = query.context.compiledSqlSlots
        val same = comparison("same")
        query.bindWhere(same, "id", 4, intType)
        query.bindWhere(same, "id", 6, intType)
        assertSame(exposed, query.context.compiledSqlSlots)
        assertEquals(4, exposed.binding(SqlParameter.SlotRef("same", 0), 0).value)
        assertEquals(6, exposed.binding(SqlParameter.SlotRef("same", 1), 0).value)
        val statement = query.build(wrapper).atomicTask
        assertEquals(listOf<Any?>(4, 6), statement.paramMap.values.toList())
    }

    /** The first bound operand of a failed range cannot leak into the next successful query. */
    @Test
    fun failedSecondReadDoesNotPublishFirstSlot() {
        val query = ReuseParent().scalar()
        val broken = SqlExpr.Binary(
            comparison("retry", SqlBinaryOperator.GreaterThan),
            SqlBinaryOperator.And,
            comparison("missing", SqlBinaryOperator.LessThan)
        )
        assertFailsWith<NoSuchElementException> {
            query.bindWhere(broken, "id", 2, intType, "absent", 8)
        }
        assertNull(query.context.where)
        assertTrue(query.context.compiledSqlSlots.isEmpty)
        query.bindWhere(comparison("retry"), "id", 5, intType)
        assertEquals(5, query.context.compiledSqlSlots.binding(SqlParameter.SlotRef("retry", 0), 0).value)
    }

    /** A stored query can still be patched and extended after a direct projection. */
    @Test
    fun namedComparisonsRespectPatchAndEarlierTask() {
        val query = ReuseParent().scalar()
        val named = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("id")))
        query.bindWhere(named, "id", 10, null)
        val first = query.toSqlQueryPlan(wrapper)
        query.bindWhere(named, "id", 20, null).patch("id" to 30)
        assertEquals(mapOf<String, Any?>("id" to 10), first.parameters)
        assertEquals(mapOf<String, Any?>("id" to 30, "id@1" to 20), query.toSqlQueryPlan(wrapper).parameters)
    }

    /**
     * The selected type can differ from the ORDER BY receiver. Its factory must run exactly
     * once during construction, ahead of a later argument evaluation and never on planning.
     */
    @Test
    fun directProjectionRespectsSortingContextFactory() {
        val events = mutableListOf<String>()
        val registration = registerKPojo {
            events.add("context")
            DirectSortRow()
        }
        try {
            val source = ReuseParent()
            val query = source.selectGeneratedProjection<ReuseParent, ReuseParent, DirectSortRow>("name", projection)
            query.bindWhere(comparison("key"), "id", 8.also { events.add("rhs") }, intType)
            query.bindOrder(order, "id")
            assertSame(source, query.pojo)
            query.toSqlQueryPlan(wrapper)
            query.toSqlQueryPlan(wrapper)
            assertEquals(listOf("context", "rhs"), events)
        } finally {
            registration.close()
        }
    }
}
