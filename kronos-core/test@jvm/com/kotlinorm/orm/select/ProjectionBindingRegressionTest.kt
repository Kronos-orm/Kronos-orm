/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.SourceBinding
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.beans.dsl.toSourceColumn
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.functions.compiledProjectValue
import com.kotlinorm.syntax.expr.SqlCaseBranch
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.testfixtures.cascade.onetoone.CarDetails
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProjectionBindingRegressionTest : MysqlTestBase() {
    /**
     * A same-table subquery can assign an alias to its parent after the first
     * column was read. Rebind the earlier expression, then reuse that new binding
     * when the outer callback resumes.
     */
    @Test
    fun `late correlation refreshes a previously unaliased binding`() {
        val outer = SubqueryUser()
        val inner = SubqueryUser()
        val context = outer.map().context
        val original = context.sourceBinding
        val id = SqlExpr.Column(outer.__tableName, "id")
        assertSame(original, context.sourceBinding)
        assertSame(id, context.bindExpr(id))

        // An inner access to the outer instance reveals the same-table correlation.
        context.withSourceScope {
            SourceIdentityScope.withFrame(SourceIdentityScope.frame(listOf(inner))) {
                SourceIdentityScope.resolveTableName(outer, outer.__tableName)
            }
            val alias = outer.__tableName + "__k1"
            assertEquals(alias, SourceIdentityScope.resolveTableName(outer, outer.__tableName))
            assertEquals(alias, context.sourceBinding.alias)
            assertEquals(SqlExpr.Column(alias, "id"), context.bindExpr(id))
        }
        assertEquals(null, original.alias)
    }

    /** An unused name after a nested suffix must not reset subsequent duplicate numbering. */
    @Test
    fun `plain and nested parameter names retain independent counters`() {
        val context = SubqueryUser().map().context
        val expr = SqlExpr.Column(columnName = "id")
        context.mergeParameters(expr, mapOf("id@4" to 4), emptyMap())
        context.mergeParameters(expr, mapOf("id" to 1, "other" to 2), emptyMap())
        context.mergeParameters(expr, mapOf("id" to 5, "other" to 3), emptyMap())
        val expected = mapOf<String, Any?>("id@4" to 4, "id" to 1, "other" to 2, "id@5" to 5, "other@1" to 3)
        assertEquals(expected, context.parameterValues)
    }

    private val foreignKey = Field("user_id", "userId", tableName = "orders")
    private val dynamic = SourceBinding(
        tableName = "orders_2026",
        dynamicTableNames = setOf("orders"),
        sourceColumnNames = setOf("user_id")
    )

    /**
     * Tenant routing can replace a table only for fields owned by that source.
     * Both metadata and SQL column references must keep the declared table when
     * no replacement table is available.
     */
    @Test
    fun `dynamic tables rebind only owned columns without changing shared field metadata`() {
        val unrelated = foreignKey.copy(columnName = "external_id")
        val unresolved = dynamic.copy(tableName = null)
        assertEquals("orders_2026", dynamic.bindField(foreignKey).tableName)
        assertEquals("orders", foreignKey.tableName)
        assertSame(unrelated, dynamic.bindField(unrelated))
        assertEquals("orders", unresolved.bindField(foreignKey).tableName)
        // SQL expression binding must respect the same ownership rules as field binding.
        val column = foreignKey.toSourceColumn(null)
        assertSame(column, unresolved.bindExpr(column))
        assertEquals(SqlExpr.Column("orders_2026", "user_id"), dynamic.bindExpr(column))
    }

    @Test
    fun `unqualified fields use explicit fallbacks without inventing blank table identifiers`() {
        val field = foreignKey.copy(tableName = "")
        assertEquals(SqlExpr.Column("fallback", "user_id"), field.toSourceColumn(SourceBinding(), "fallback"))
        assertEquals(SqlExpr.Column(columnName = "user_id"), field.toSourceColumn(SourceBinding(), null))
        assertEquals(SqlExpr.Column(columnName = "user_id"), field.toSourceColumn(null, ""))
        assertEquals(SqlExpr.Column("orders_2026", "user_id"), field.toSourceColumn(dynamic, "fallback"))
    }

    /**
     * A derived query publishes renamed output labels. Bind the selector, each result
     * arm and the fallback independently, but do not rewrite a same-named column
     * in another source or the body of a membership subquery.
     */
    @Test
    fun `derived aliases propagate through case and in without crossing nested scopes`() {
        val binding = SourceBinding(
            alias = "q", derived = true,
            derivedOutputNamesByColumn = mapOf("user_id" to "owner", "status" to "status")
        )
        val id = SqlExpr.Column("q", "user_id")
        val owner = SqlExpr.Column("q", "owner")
        val status = SqlExpr.Column("q", "status")
        val other = SqlExpr.Column("other", "user_id")
        val nested = SqlInRightOperand.Subquery(SubqueryUser().map { it.id }.toSqlQuery())

        // The same source column occurs in both a branch and a nullable fallback.
        val input = SqlExpr.SimpleCase(status, listOf(SqlCaseBranch(SqlExpr.NumberLiteral("1"), id)), id)
        val expected = SqlExpr.SimpleCase(status, listOf(SqlCaseBranch(SqlExpr.NumberLiteral("1"), owner)), owner)
        assertEquals(expected, binding.bindExpr(input))
        assertEquals(expected.copy(default = null), binding.bindExpr(input.copy(default = null)))
        assertEquals(SqlExpr.In(owner, nested), binding.bindExpr(SqlExpr.In(id, nested)))
        assertEquals(SqlExpr.In(owner, SqlInRightOperand.Values(listOf(owner, other))),
            binding.bindExpr(SqlExpr.In(id, SqlInRightOperand.Values(listOf(id, other)))))
        assertEquals(owner, binding.projectionColumn(foreignKey))
        assertEquals("unknown", binding.columnName(Field("unknown", "")))
        assertEquals("user_id", binding.copy(alias = null).columnName(foreignKey))
    }

    /**
     * Replace a distinct projection with an explicit key and a navigation property.
     * Only the key is selectable SQL. Asking for a relation alone restores default
     * columns so there is still a source row to hydrate.
     */
    @Test
    fun `replacing the selected fields resets distinct and keeps cascade fields out of SQL`() {
        val row = CarDetails()
        val context = row.map().distinct().context
        val key = row.__columns.single { it.name == "carId" }
        val relation = row.__columns.single { it.name == "car" }
        context.setSelectedFields(listOf(key, relation))
        assertEquals(listOf(key), context.selectedFields.toList())
        assertEquals(listOf(relation), context.cascadeFields.toList())
        assertEquals(mapOf("carId" to key), context.selectedFieldsByOutputName)
        assertFalse(context.distinct)
        assertFalse(context.selectAll)
        // A relation does not form a standalone SQL select list.
        context.setSelectedFields(listOf(relation))
        assertTrue(context.selectAll)
    }

    /**
     * Both scalar and expression labels participate in cursor alias reservation.
     * The hidden primary key cannot overwrite either user value, even when only
     * letter case distinguishes the requested name from the generated name.
     */
    @Test
    fun `cursor labels reserve scalar and computed projection names before adding the key`() {
        val query = SubqueryUser().map().sortedBy { it.id }
        val items = KTableForSelect<SubqueryUser>()
        items.addScalarSubquery(SubqueryOrder().map { it.userId }.take(1), "__KRONOS_CURSOR_ID")
        items.addRawSql("1", "__kronos_cursor_id_1")
        query.context.setProjectionItems(items.projectionItems, emptyList())

        // Neither projection exposes the ordered id. It must be fetched under a new label.
        query.context.prepareCursorOrder()
        assertEquals("__kronos_cursor_id_2", query.context.cursorOnlySelectFields.single().second)
        val alias = "page"
        val scalar = items.projectionItems.first()
        assertSame(scalar, items.projectionItems.qualifyProjectionItems(alias).first())
        val sort = SelectOrderItem.SelectableItem(SubqueryOrder().map { it.id }.take(1), SqlOrdering.Desc)
        assertSame(sort, sort.qualifySource(alias))
    }

    @Test
    fun `aliased literals retain SQL null and do not interpret quoted text as an expression`() {
        val scope = KTableForSelect<SubqueryUser>()
        compiledProjectValue(scope, null, "empty")
        compiledProjectValue(scope, "O'Neil", "label")
        val projected = scope.selectItems.filterIsInstance<SqlSelectItem.Expr>()
        assertEquals(listOf("empty", "label"), projected.map { it.alias })
        assertEquals(listOf(SqlExpr.NullLiteral, SqlExpr.StringLiteral("O'Neil")), projected.map { it.expr })
        assertEquals(projected.map { it.expr }, projected.map { it.metadata?.expression })
    }

    @Test
    fun `grouping accepts expression items but rejects a scalar subquery as the sole key`() {
        val query = SubqueryUser().map().groupBy { addRawSql("1") }
        val previous = query.context.groupByItems
        assertEquals(listOf(SqlExpr.NumberLiteral("1")), previous)
        val nested = SubqueryOrder().map { it.userId }.take(1)
        assertFailsWith<EmptyFieldsException> {
            query.groupBy { addScalarSubquery(nested, "owner") }
        }
        assertEquals(previous, query.context.groupByItems)
    }
}
