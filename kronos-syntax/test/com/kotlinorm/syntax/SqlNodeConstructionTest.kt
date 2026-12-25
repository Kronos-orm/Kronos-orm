/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax

import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.render.col
import com.kotlinorm.syntax.render.cols
import com.kotlinorm.syntax.render.id
import com.kotlinorm.syntax.render.num
import com.kotlinorm.syntax.render.str
import com.kotlinorm.syntax.render.toSql
import com.kotlinorm.syntax.statement.SqlDdlStatement
import com.kotlinorm.syntax.statement.SqlIndexDefinition
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlTableConstraint
import com.kotlinorm.syntax.table.SqlGraphExportMode
import com.kotlinorm.syntax.table.SqlGraphPattern
import com.kotlinorm.syntax.table.SqlGraphPatternTerm
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJsonColumn
import com.kotlinorm.syntax.table.SqlRowPattern
import com.kotlinorm.syntax.table.SqlRowPatternSubsetItem
import com.kotlinorm.syntax.table.SqlRowPatternTerm
import com.kotlinorm.syntax.table.SqlTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Compile-time and equality fixture for Kotlin 2.5 full value class support. */
private value class FullValueClassFixture(val text: String, val ordinal: Int)

/** Reject malformed syntax at construction time, even when a caller skips dialect validation. */
class SqlNodeConstructionTest {
    @Test
    fun fullValueClassWithMultiplePropertiesPreservesItsValue() {
        val value = FullValueClassFixture("identifier", 2)
        assertEquals(FullValueClassFixture("identifier", 2), value)
        assertEquals("identifier", value.text)
        assertEquals(2, value.ordinal)
        val boxed: List<Any?> = listOf(value, null, FullValueClassFixture("identifier", 3))
        assertEquals(value, boxed.first() as FullValueClassFixture)
        assertEquals(3, boxed.toSet().size)
    }

    /** Snapshot qualified parts before rendering and preserve a dotted single label verbatim. */
    @Test
    fun identifierFactoriesPreserveQuotingAndHashKeys() {
        val parts = mutableListOf("db", "ledger")
        val path = SqlIdentifier.of(parts)
        val labels = mapOf(path to "table")
        parts.clear()
        val copy = SqlIdentifier.of("db", "ledger")
        assertEquals("table", labels[copy])
        assertEquals("\"db\".\"ledger\"", SqlTable.Ident("unused", identifier = path).toSql())
        val label = SqlIdentifier.of("db.ledger")
        assertTrue(label !in labels)
        assertEquals("\"db.ledger\"", SqlTable.Ident("unused", identifier = label).toSql())
    }

    @Test
    fun identifiersRequireEveryPartIncludingTheSchema() {
        rejects("identifier") { SqlIdentifier.of(emptyList()) }
        rejects("blank") { SqlIdentifier.of("db", " ", "ledger") }
        val identifier = SqlIdentifier.of(listOf("db", "ledger"))
        assertEquals("ledger", identifier.last)
        assertEquals("db.ledger", identifier.canonical)
    }

    /** Single labels and qualified paths can have the same display text but different quoting. */
    @Test
    fun aSingleLabelDoesNotSplitAtDots() {
        rejects("blank") { SqlIdentifier.of("  ") }
        val label = SqlIdentifier.of("db.ledger")
        assertEquals(listOf("db.ledger"), label.parts)
        assertEquals("db.ledger", label.last)
        assertEquals(SqlIdentifier.of("db", "ledger").canonical, label.canonical)
        assertEquals(label, SqlIdentifier.of(*arrayOf("db.ledger")))
        assertEquals(listOf(label), listOf("db.ledger").map(SqlIdentifier::of))
    }

    /** Construction retains a live list, while the iterable factory takes a snapshot. */
    @Test
    fun canonicalNameTracksTheCurrentNumberOfParts() {
        val source = mutableListOf("ledger")
        val live = SqlIdentifier(source)
        val snapshot = SqlIdentifier.of(source)
        source.add(0, "db")
        assertEquals("db.ledger", live.canonical)
        assertEquals("ledger", snapshot.canonical)
        source.removeAt(1)
        assertEquals("db", live.canonical)
        source.clear()
        assertEquals("", live.canonical)
    }

    @Test
    fun aDefaultCannotReplaceACaseBranch() {
        rejects("WHEN") { SqlExpr.Case(emptyList(), num("0")) }
        rejects("WHEN") { SqlExpr.SimpleCase(col("kind"), emptyList(), num("0")) }
        rejects("COALESCE") { SqlExpr.Coalesce(emptyList()) }
        rejects("Tuple") { SqlExpr.Tuple(emptyList()) }
        rejects("IN values") { SqlInRightOperand.Values(emptyList()) }
        rejects("blank") { SqlExpr.UnsafeRaw("  \t") }
    }

    @Test
    fun anEmptyGroupingSetIsAnExplicitItem() {
        rejects("GROUP BY") { SqlGroup(items = emptyList()) }
        rejects("CUBE") { SqlGroupingItem.Cube(emptyList()) }
        rejects("ROLLUP") { SqlGroupingItem.Rollup(emptyList()) }
        rejects("GROUPING SETS") { SqlGroupingItem.GroupingSets(emptyList()) }
        rejects("GROUPING") { SqlExpr.Grouping(emptyList()) }
        val sets = SqlGroupingItem.GroupingSets(listOf(SqlGroupingItem.EmptyGroup))
        assertEquals(SqlGroupingItem.EmptyGroup, sets.items.single())
    }

    @Test
    fun valuesRejectEmptyRowsEvenAfterAValidRow() {
        rejects("one row") { SqlQuery.Values(emptyList()) }
        rejects("rows") { SqlQuery.Values(listOf(listOf(num("1")), emptyList())) }
        rejects("WITH") { SqlQuery.With(withItems = emptyList(), query = SqlQuery.Select()) }
        rejects("USING") { SqlJoinCondition.Using(emptyList()) }
    }

    @Test
    fun tableAndIndexDefinitionsNeedColumns() {
        rejects("CREATE TABLE") { SqlDdlStatement.CreateTable(id("ledger"), emptyList()) }
        rejects("CREATE INDEX") { SqlDdlStatement.CreateIndex(id("ix"), id("ledger"), emptyList()) }
        rejects("Index definition") { SqlIndexDefinition(id("ix"), emptyList()) }
        rejects("PRIMARY KEY") { SqlTableConstraint.PrimaryKey(columns = emptyList()) }
        rejects("UNIQUE") { SqlTableConstraint.Unique(columns = emptyList()) }
        rejects("property name") {
            SqlDdlStatement.SqlServerExtendedPropertyComment(id("ledger"), comment = "note", propertyName = " ")
        }
    }

    @Test
    fun aForeignKeyRequiresBothSidesAfterCopying() {
        val key = SqlTableConstraint.ForeignKey(
            columns = cols("owner_id"), referencedTable = id("owner"), referencedColumns = cols("id")
        )
        rejects("one column") { key.copy(columns = emptyList()) }
        rejects("referenced column") { key.copy(referencedColumns = emptyList()) }
    }

    @Test
    fun jsonPathAloneDoesNotDefineAnyColumns() {
        rejects("JSON_TABLE") { SqlTable.Json(expr = col("data"), path = str("$"), columns = emptyList()) }
        rejects("Nested JSON") { SqlJsonColumn.Nested(str("$.items"), columns = emptyList()) }
    }

    @Test
    fun graphMatchesAndExportsHaveIndependentRequirements() {
        val pattern = SqlGraphPattern(term = SqlGraphPatternTerm.Vertex("v"))
        val graph = SqlTable.Graph(name = "g", patterns = listOf(pattern), columns = listOf(SqlSelectItem.Expr(col("v", "id"))))
        rejects("one pattern") { graph.copy(patterns = emptyList()) }
        rejects("output column") { graph.copy(columns = emptyList()) }
        rejects("EXCEPT") { SqlGraphExportMode.AllSingletons(emptyList()) }
        rejects("EXPORT SINGLETONS") { SqlGraphExportMode.Singletons(emptyList()) }
    }

    @Test
    fun rowPatternsRequireVariablesAndDefinitions() {
        rejects("DEFINE") { SqlRowPattern(pattern = SqlRowPatternTerm.Pattern("A"), define = emptyList()) }
        rejects("PERMUTE") { SqlRowPatternTerm.Permute(emptyList()) }
        rejects("SUBSET") { SqlRowPatternSubsetItem("A", emptyList()) }
    }

    private fun rejects(reason: String, create: () -> SqlNode) {
        val failure = assertFailsWith<IllegalArgumentException> { create() }
        assertTrue(reason in failure.message.orEmpty(), failure.message)
    }
}
