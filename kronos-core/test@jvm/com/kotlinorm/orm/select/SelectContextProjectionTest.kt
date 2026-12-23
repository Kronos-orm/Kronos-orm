/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SelectContextProjectionTest : MysqlTestBase() {
    /** Keep the field reference and the original label after callback-owned collections change. */
    @Test
    fun aSingleProjectionOwnsItsLabel() {
        val context = SubqueryUser().select().context
        val field = Field("user_id", "userId")
        val callback = KTableForSelect<SubqueryUser>()
        callback.addField(field)
        context.setProjectionItems(callback.projectionItems, callback.fields)
        // Mutating the callback or the descriptor must not rename the captured label.
        callback.fields.clear()
        callback.projectionItems.clear()
        field.name = "renamed"
        assertSame(field, context.selectedFieldsByOutputName["userId"])
        assertEquals(1, context.projectionItems.size)
    }

    /** Repeated fields must advance from the last numeric suffix, including nested and Unicode names. */
    @Test
    fun suffixHistorySurvivesRangeAndNestedParameters() {
        val context = SubqueryUser().select().context
        val expression = SqlExpr.Column(columnName = "id")
        val names = listOf("id", "nested@id", "用户", "number@x")
        for (name in names) {
            // The second merge must skip previously reserved numeric suffixes.
            context.mergeParameters(expression, mapOf(name to 1, "$name@0012" to 2), emptyMap())
            context.mergeParameters(expression, mapOf(name to 3), emptyMap())
            assertEquals(3, context.parameterValues["$name@13"])
        }
        assertEquals(12, context.parameterValues.size)
    }
}
