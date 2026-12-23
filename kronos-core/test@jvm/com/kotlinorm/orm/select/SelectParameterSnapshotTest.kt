/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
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
        val context = SubqueryUser().map().context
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
        val source = SubqueryUser().map().context
        val copy = SubqueryUser().map().context
        copy.copyStateFrom(source)
        source.setSelectedFields(listOf(source.allColumns.first { it.name == "name" }))
        assertTrue(copy.selectedFields.isEmpty())
        assertTrue(copy.cascadeFields.isEmpty())
        assertTrue(copy.selectAll)
        assertEquals(listOf("name"), source.selectedFields.map { it.name })
    }
}
