/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SelectParameterSnapshotTest : MysqlTestBase() {
    /**
     * A predicate with one bound value may still repeat its placeholder. A
     * second predicate must rename both occurrences without changing the first
     * binding or losing the associated field descriptor for a nullable value.
     */
    @Test
    fun oneBindingPreservesExplicitSuffixAndFieldOnCollision() {
        val context = SubqueryUser().select().context
        val id = context.allColumns.first { it.name == "id" }
        val parameter = SqlExpr.Parameter(SqlParameter.Named("id"))
        assertSame(parameter, context.mergeParameters(parameter, mapOf("id" to null), mapOf("id" to id)))

        // Reserve a noncontiguous suffix in a nested expression before reusing the base.
        val nested = SqlExpr.Parameter(SqlParameter.Named("id@8"))
        assertSame(nested, context.mergeParameters(nested, mapOf("id@8" to 8), emptyMap()))
        val repeated = SqlExpr.Binary(parameter, SqlBinaryOperator.Equal, parameter)
        val next = context.mergeParameters(repeated, mapOf("id" to 9), mapOf("id" to id))
        val renamed = SqlExpr.Parameter(SqlParameter.Named("id@9"))
        assertEquals(SqlExpr.Binary(renamed, SqlBinaryOperator.Equal, renamed), next)
        assertEquals(linkedMapOf<String, Any?>("id" to null, "id@8" to 8, "id@9" to 9), context.parameterValues)
        assertSame(id, context.parameterFields["id@9"])
    }

    /** Copied implicit selections remain implicit after their original query is narrowed. */
    @Test
    fun replacingAProjectionLeavesEarlierCopiesAlone() {
        val source = SubqueryUser().select().context
        val copy = SubqueryUser().select().context
        copy.copyStateFrom(source)
        source.setSelectedFields(listOf(source.allColumns.first { it.name == "name" }))
        assertTrue(copy.selectedFields.isEmpty())
        assertTrue(copy.cascadeFields.isEmpty())
        assertTrue(copy.selectAll)
        assertEquals(listOf("name"), source.selectedFields.map { it.name })
    }

    /**
     * A correlated filter can fail after both aliases have been reserved. The outer
     * callback must still see its alias, and the following query on this same thread
     * must not resolve either old receiver through the failed callback's frame.
     */
    @Test
    fun failedInnerSelectRestoresItsParentFrame() {
        val outer = SubqueryUser()
        val inner = SubqueryUser()
        val context = inner.select().context
        val parent = SourceIdentityScope.frame(listOf(outer))
        SourceIdentityScope.withFrame(parent) {
            assertFailsWith<IllegalStateException> {
                context.withSourceScope {
                    // Reading the outer row last creates two aliases for this self-correlation.
                    assertEquals(inner.__tableName, SourceIdentityScope.resolveTableName(inner, "fallback"))
                    assertEquals("${outer.__tableName}__k1", SourceIdentityScope.resolveTableName(outer, "fallback"))
                    assertEquals("${inner.__tableName}__k2", SourceIdentityScope.resolveTableName(inner, "fallback"))
                    error("failed inner query")
                }
            }
            assertEquals("fallback", SourceIdentityScope.resolveTableName(inner, "fallback"))
            assertEquals("${outer.__tableName}__k1", SourceIdentityScope.resolveTableName(outer, "fallback"))
        }
        assertEquals("fallback", SourceIdentityScope.resolveTableName(outer, "fallback"))
    }

    /**
     * Concurrent keyset readers may reuse a query shape but never a previous
     * worker's cursor or page size. Exercise first, sparse and end-of-range
     * keys against the real MySQL renderer without assuming a dense sequence.
     */
    @Test
    fun fourSeekReadersKeepTheirOwnBoundAndLimit() {
        val workers = Executors.newFixedThreadPool(4)
        try {
            val requests = (0..3).map { worker ->
                workers.submit {
                    val wrapper = SampleMysqlJdbcWrapper()
                    // Consecutive requests alternate equal and different page sizes.
                    for (start in listOf(0, 19, 9000, 99999)) {
                        val after = start + worker
                        val count = if (start == 9000) 100 else worker + 1
                        val task = SubqueryUser().select().where { it.id > after }
                            .orderBy { it.id }.take(count).cascade(false).build(wrapper).atomicTask
                        assertEquals(listOf<Any?>(after), task.paramMap.values.toList())
                        assertTrue(task.sql.contains(" > :"))
                        assertTrue(task.sql.contains("ORDER BY"))
                        assertTrue(task.sql.endsWith("LIMIT $count"))
                        assertTrue("OFFSET" !in task.sql)
                    }
                }
            }
            requests.forEach { it.get() }
        } finally {
            workers.shutdownNow()
        }
    }

    /**
     * An internally captured key batch can be reused by planning and pagination.
     * Every edit, including an explicit patch, must detach before it becomes visible
     * to the caller. No slot storage is needed for these named placeholders.
     */
    @Test
    fun capturedMembershipIsStableUntilTheFirstMutation() {
        val query = ReuseParent().select()
        val context = query.context
        val keys = arrayListOf(4, 8, 16)
        context.andWhereIn("id", "id", keys)
        keys.clear()
        val first = query.toSqlQueryPlan()
        assertNull(context.slotScope)
        assertSame(context.capturedValues, first.parameters)
        assertEquals(listOf<Any?>(4, 8, 16), first.parameters.values.toList())

        // Patching a clause and editing a page copy must leave the original values intact.
        val page = ReuseParent().select().context
        page.copyStateFrom(context)
        assertSame(first.parameters, page.capturedValues)
        page.parameterValues["id"] = 5
        query.patch("id@2" to 18)
        val patched = query.toSqlQueryPlan()
        assertNotSame(first.parameters, patched.parameters)
        assertEquals(listOf<Any?>(4, 8, 18), patched.parameters.values.toList())
        assertEquals(5, page.capturedValues["id"])
        context.parameterValues.clear()
        assertEquals(listOf<Any?>(4, 8, 16), first.parameters.values.toList())
    }

    /**
     * A retained mutable view receives each generated parameter in order. If an
     * iterator observes the partial state and then fails, keep the same view and
     * the already bound entries without publishing a half-built SQL predicate.
     */
    @Test
    fun liveMembershipKeepsAnEscapedMapAndIteratorSideEffects() {
        val context = ReuseParent().select().context
        val escaped = context.parameterValues
        context.andWhereIn("id", "id", arrayListOf(4, 5))
        assertSame(escaped, context.parameterValues)
        assertEquals(listOf<Any?>(4, 5), escaped.values.toList())

        val observed = ReuseParent().select().context
        val keys = object : AbstractCollection<Any>() {
            override val size = 2
            override fun iterator() = iterator<Any> {
                yield(7)
                assertEquals(7, observed.parameterValues["id"])
                error("failed key")
            }
        }
        val error = assertFailsWith<IllegalStateException> { observed.andWhereIn("id", "id", keys) }
        assertEquals("failed key", error.message)
        assertEquals(7, observed.parameterValues["id"])
        assertNull(observed.where)
    }

    /** A fresh cascade query must reserve the entire IN block before the next predicate. */
    @Test
    fun membershipKeepsParentOrderAndReservesItsLastSuffix() {
        val context = SubqueryUser().select().context
        context.andWhereIn("owner_id", "ownerId", listOf(90, 3, 26))
        val membership = context.where as SqlExpr.In
        assertEquals(SqlExpr.Column(columnName = "owner_id"), membership.expr)
        assertEquals(listOf("ownerId", "ownerId@1", "ownerId@2"), membership.names())
        val ref = SqlExpr.Parameter(SqlParameter.Named("ownerId"))
        val next = context.mergeParameters(ref, mapOf("ownerId" to 5), emptyMap())
        assertEquals(SqlExpr.Parameter(SqlParameter.Named("ownerId@3")), next)
        assertEquals(listOf<Any?>(90, 3, 26, 5), context.parameterValues.values.toList())
    }

    /**
     * Repeated filters and names that already end in a suffix must bind just
     * like an ordinary imported predicate, including holes in the suffix sequence.
     */
    @Test
    fun membershipRenamesExistingAndExplicitlyNumberedKeys() {
        val context = SubqueryUser().select().context
        val ref = SqlExpr.Parameter(SqlParameter.Named("id"))
        context.mergeParameters(ref, mapOf("id" to 1, "id@8" to 8), emptyMap())
        context.andWhereIn("id", "id", listOf(91, 92))
        // The first collision advances the high-water mark. The explicit @1 remains free.
        assertEquals(listOf("id@9", "id@1"), (context.where as SqlExpr.In).names())
        context.andWhereIn("id", "id@8", listOf(93, 94))
        val right = (context.where as SqlExpr.Binary).right as SqlExpr.In
        assertEquals(listOf("id@10", "id@8@1"), right.names())
        assertEquals(listOf<Any?>(1, 8, 91, 92, 93, 94), context.parameterValues.values.toList())
    }

    /**
     * The cached layout must not retain query values or a caller's mutable IN list.
     * Alternate different widths and key names across four readers, including a final
     * short batch and an oversized batch that uses the general binder.
     */
    @Test
    fun independentCascadeBatchesKeepNamesAndValuesLocal() {
        val workers = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..4).map { worker ->
                workers.submit {
                    val name = if (worker % 2 == 0) "parent" else "owner"
                    for (size in listOf(100, 100, 257, 2, 1)) {
                        val context = SubqueryUser().select().context
                        val values = List(size) { worker * 1000 + it }
                        context.andWhereIn("owner_id", name, values)
                        val membership = context.where as SqlExpr.In
                        val names = List(size) { if (it == 0) name else "$name@$it" }
                        assertEquals(names, membership.names())
                        assertEquals(names, context.parameterValues.keys.toList())
                        assertEquals<List<Any?>>(values, context.parameterValues.values.toList())
                        // Editing one query must not clear the next query’s placeholder list.
                        val items = (membership.`in` as SqlInRightOperand.Values).items
                        (items as MutableList<SqlExpr>).clear()
                    }
                }
            }
            jobs.forEach { it.get() }
        } finally {
            workers.shutdownNow()
        }
    }

    /** Extract the ordered placeholders to verify that expression and bindings agree. */
    private fun SqlExpr.In.names(): List<String> = (`in` as SqlInRightOperand.Values).items.map {
        ((it as SqlExpr.Parameter).parameter as SqlParameter.Named).name
    }
}
