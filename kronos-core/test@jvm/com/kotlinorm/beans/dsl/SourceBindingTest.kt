package com.kotlinorm.beans.dsl

import com.kotlinorm.syntax.expr.SqlCaseBranch
import com.kotlinorm.syntax.expr.SqlExpr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SourceBindingTest {
    private val original = Field("user_id", "userId", tableName = "users")
    private val dynamic = SourceBinding(
        tableName = "users_12", dynamicTableNames = setOf("users"), sourceColumnNames = setOf("user_id")
    )
    private val derived = SourceBinding(
        alias = "ranked", derived = true, derivedOutputNamesByColumn = mapOf("user_id" to "uid", "rn" to "rn")
    )

    @Test
    fun dynamicBindingRequiresBothSourceAndColumnMembership() {
        val other = original.copy(columnName = "external")
        assertSame(other, dynamic.bindField(other))
        assertEquals("users_12", dynamic.bindField(original).tableName)
        assertEquals("users", original.tableName)
        val unresolved = dynamic.copy(tableName = null)
        assertEquals("users", unresolved.bindField(original).tableName)
        assertEquals(SqlExpr.Column("users", "user_id"), unresolved.bindExpr(SqlExpr.Column("users", "user_id")))
    }

    @Test
    fun unnamedFieldsUseTheMostSpecificAvailableSource() {
        val field = original.copy(tableName = "")
        assertEquals(SqlExpr.Column("users_12", "user_id"), dynamic.column(field, "fallback"))
        assertEquals(SqlExpr.Column("fallback", "user_id"), SourceBinding().column(field, "fallback"))
        assertEquals(SqlExpr.Column(null, "user_id"), SourceBinding().column(field, null))
        assertEquals(SqlExpr.Column(null, "user_id"), field.toSourceColumn(null, " "))
        assertEquals(SqlExpr.Column(null, "user_id"), field.toSourceColumn(null, null))
    }

    @Test
    fun derivedOutputNamesOnlyApplyInsideAnAliasedScope() {
        assertEquals(SqlExpr.Column("ranked", "uid"), derived.projectionColumn(original))
        val blank = original.copy(columnName = "age", name = "")
        assertEquals("age", derived.columnName(blank))
        assertEquals("ageAlias", derived.columnName(blank.copy(name = "ageAlias")))
        val unaliased = derived.copy(alias = null)
        assertEquals("user_id", unaliased.columnName(original))
        assertEquals(SqlExpr.Column(null, "user_id"), unaliased.projectionColumn(original))
    }

    @Test
    fun renamedColumnsPreserveUnrelatedQualifiersAndIdentifiers() {
        val physical = SqlExpr.Column("ranked", "user_id")
        assertEquals(SqlExpr.Column("ranked", "uid"), derived.bindExpr(physical))
        val untouched = listOf(SqlExpr.Column("other", "user_id"), SqlExpr.Column("ranked", "rn"),
            SqlExpr.Column("ranked", "unknown"))
        untouched.forEach { assertSame(it, derived.bindExpr(it)) }
        assertSame(physical, derived.copy(alias = null).bindExpr(physical))
    }

    @Test
    fun conditionalBranchesAndDefaultsRebindRecursively() {
        val input = SqlExpr.Column("users", "user_id")
        val output = SqlExpr.Column("users_12", "user_id")
        assertEquals(conditionalExpressions(output), dynamic.bindExpr(conditionalExpressions(input)))
    }

    /** Build the same expression tree independently for a logical and a physical source.
     * Include absent defaults and escape expressions to verify optional operands survive rebinding.
     */
    private fun conditionalExpressions(column: SqlExpr.Column): SqlExpr.Tuple {
        val branch = SqlCaseBranch(column, column)
        // Include both forms of CASE and nullable operands within a nested collection.
        return SqlExpr.Tuple(listOf(
            SqlExpr.SimpleCase(column, listOf(branch), column),
            SqlExpr.SimpleCase(column, listOf(branch)),
            SqlExpr.Case(listOf(branch), column),
            SqlExpr.Case(listOf(branch)),
            SqlExpr.Array(listOf(SqlExpr.Like(column, column, column), SqlExpr.Like(column, column))),
            SqlExpr.NullIf(SqlExpr.Coalesce(listOf(column, column)), column),
            SqlExpr.Between(column, column, column)
        ))
    }
}
