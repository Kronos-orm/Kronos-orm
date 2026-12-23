/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.render.SqlDialect
import com.kotlinorm.syntax.render.SqlRenderContext
import com.kotlinorm.syntax.render.toRenderedSql
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class SelectSqlTemplateTest {
    private val source = object : KronosDataSourceWrapper by NoneDataSourceWrapper {
        override val dbType = DBType.H2
        override val sqlDialect = SqlDialect.H2
    }
    private val id = SqlExpr.Column("e", "id")
    private val value = SqlExpr.Parameter(SqlParameter.Named("value"))
    private val query = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(id)),
        from = listOf(SqlTable.Ident("entry", SqlTableAlias("e"))),
        where = SqlExpr.Binary(id, SqlBinaryOperator.Equal, value)
    )

    /**
     * Use an isolated cache so concurrent renderers cannot displace the entry under test.
     * A raw statement must not evict the last safe template. Equivalent fresh ASTs reuse
     * its SQL string while rebinding both bounds in lexical order.
     */
    @Test
    fun repeatedRangeUsesOnlyTheSqlAndRebindsCurrentValues() {
        val cache = SelectSqlTemplates()
        val range = query.copy(
            where = SqlExpr.Between(id, value, SqlExpr.Parameter(SqlParameter.Named("high"))),
            orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Asc))
        )
        val first = cache.render(range, SqlDialect.MySql, mapOf("value" to 1, "high" to 10))
        cache.render(query.copy(where = SqlExpr.UnsafeRaw("id = 5")), SqlDialect.MySql, emptyMap())
        val second = cache.render(range.copy(), SqlDialect.MySql, mapOf("value" to 2, "high" to 11))
        assertSame(first.sql, second.sql)
        assertEquals(listOf<Any?>(1, 10), first.orderedParameters)
        assertEquals(listOf<Any?>(2, 11), second.orderedParameters)
    }

    /** The Core lexer retains the full suffixed name even when syntax also sees its prefix. */
    @Test
    fun suffixedBoundsAreFilteredToLexicalPositionsAfterEachHit() {
        val range = query.copy(where = SqlExpr.Between(id, value, SqlExpr.Parameter(SqlParameter.Named("value@1"))))
        for (low in 1..2) {
            val row = range.renderPreparedForCore(source, mapOf("value" to low, "value@1" to low + 10))
            assertEquals(listOf("value", "value@1"), row.parameterNames)
            assertEquals(listOf<Any?>(low, low + 10), row.orderedParameters)
        }
    }

    /**
     * An equivalent, independently rebuilt projection should match by index at every level.
     * Reset counters after construction because SqlIdentifier itself validates all parts.
     * The fresh values still belong exclusively to the second call.
     */
    @Test
    fun warmProjectionAndIdentifierComparisonUsesIndexes() {
        val cache = SelectSqlTemplates()
        val cold = cache.render(query, SqlDialect.H2, mapOf("value" to 1))
        val parts = TraversalProbe(listOf("id"))
        val column = id.copy(identifier = SqlIdentifier(parts))
        val columns = TraversalProbe(listOf(SqlSelectItem.Expr(column)))
        val equivalent = query.copy(select = columns, where = SqlExpr.Binary(column, SqlBinaryOperator.Equal, value))
        parts.iterators = 0
        val warm = cache.render(equivalent, SqlDialect.H2, mapOf("value" to 2))
        assertSame(cold.sql, warm.sql)
        assertEquals(listOf<Any?>(2), warm.orderedParameters)
        assertEquals(0, columns.iterators)
        assertEquals(0, parts.iterators)
    }

    /**
     * The JVM strings Aa and BB have identical hashes. Changing just the last identifier
     * part must invalidate the SQL even though the list length and hash stay unchanged.
     */
    @Test
    fun nestedIdentifierChangeWithEqualHashDoesNotReuseSql() {
        val parts = mutableListOf("entry", "Aa")
        val reference = SqlExpr.SourceColumn(SqlIdentifier(parts))
        val projection = query.copy(select = listOf(SqlSelectItem.Expr(reference)))
        val cache = SelectSqlTemplates()
        val before = cache.render(projection, SqlDialect.MySql, emptyMap())
        parts[1] = "BB"
        val after = cache.render(projection, SqlDialect.MySql, emptyMap())
        assertNotEquals(before.sql, after.sql)
        assertEquals(projection.toRenderedSql(SqlRenderContext(SqlDialect.MySql)), after)
    }

    /** Count ordinary and bidirectional traversals while leaving indexed reads unchanged. */
    private class TraversalProbe<T>(private val items: List<T>) : List<T> by items {
        var iterators = 0

        override fun equals(other: Any?): Boolean = this === other || items == other
        override fun hashCode(): Int = items.hashCode()
        override fun iterator(): Iterator<T> = items.iterator().also { iterators++ }
        override fun listIterator(): ListIterator<T> = items.listIterator().also { iterators++ }
        override fun listIterator(index: Int): ListIterator<T> = items.listIterator(index).also { iterators++ }
    }

    /** An observable parameter map must be read once per distinct name, even on a template hit. */
    @Test
    fun repeatsLookupAndPropagatesErrors() {
        val repeated = query.copy(where = SqlExpr.Between(id, value, value))
        var reads = 0
        val parameters = object : Map<String, Any?> by emptyMap() {
            override fun get(key: String): Any {
                assertEquals("value", key)
                if (++reads == 3) error("lookup failed")
                return reads
            }
        }
        assertEquals(listOf<Any?>(1, 1), repeated.renderPreparedForCore(source, parameters).orderedParameters)
        assertEquals(listOf<Any?>(2, 2), repeated.renderPreparedForCore(source, parameters).orderedParameters)
        val error = assertFailsWith<IllegalStateException> { repeated.renderPreparedForCore(source, parameters) }
        assertEquals("lookup failed", error.message)
    }

    /** The outer SELECT list and each identifier's parts may be mutable despite their List types. */
    @Test
    fun changedIdentifierAndProjectionCannotReuseStaleSql() {
        val parts = mutableListOf("name")
        val selected = SqlExpr.Column(columnName = "name", identifier = SqlIdentifier(parts))
        val items = mutableListOf(SqlSelectItem.Expr(selected))
        val dynamic = query.copy(select = items)
        val original = dynamic.renderPreparedForCore(source, emptyMap())
        parts[0] = "email"
        val changed = dynamic.renderPreparedForCore(source, emptyMap())
        assertNotEquals(original.sql, changed.sql)
        items.add(SqlSelectItem.Expr(id))
        val expanded = dynamic.renderPreparedForCore(source, emptyMap())
        assertNotEquals(changed.sql, expanded.sql)
        assertEquals(dynamic.toRenderedSql(SqlRenderContext(SqlDialect.H2)), expanded)
    }

    /**
     * The alias scope changes dialect quoting even though the visible alias is identical.
     * The table qualifier, ordering and predicate must also follow each request.
     */
    @Test
    fun matchesCompleteDialectAndProjectionMetadata() {
        val metadata = SqlSelectItemAliasMetadata(
            "key", id, SqlSelectItemSourceScope.Selected, SqlSelectItemSource("e", "id")
        )
        val item = SqlSelectItem.Expr(id, "key", metadata)
        val selected = query.copy(select = listOf(item), orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Desc)))
        val aggregate = selected.copy(select = listOf(item.copy(metadata = metadata.copy(scope = SqlSelectItemSourceScope.Aggregate))))
        val variants = listOf(selected, aggregate, selected.copy(where = null), selected.copy(orderBy = emptyList()))
        for (dialect in listOf(SqlDialect.MySql, SqlDialect.Standard, SqlDialect.Standard.copy(leftQuote = "[", rightQuote = "]"))) {
            for (variant in variants) assertMatchesSyntax(variant, dialect)
        }
    }

    /** Rebinding must respect per-occurrence list expansion and current cardinality. */
    @Test
    fun inListAndScalarShareSqlButNotExpansionMetadata() {
        val first = renderMembership(listOf(1, 2), true)
        val second = renderMembership(listOf(3), true)
        val scalar = renderMembership(listOf(4, 5), false)
        assertEquals(listOf<Any?>(1, 2), first.jdbcParamList.toList())
        assertEquals(listOf<Any?>(3), second.jdbcParamList.toList())
        assertEquals(listOf<Any?>(listOf(4, 5)), scalar.jdbcParamList.toList())
    }

    /**
     * Alternate an ordinary parent read and a child lookup with explicit placeholders.
     * Change values, then mutate the caller's list. Neither the old values nor the new
     * ordering may leak into the immutable template retained for the original query.
     */
    @Test
    fun alternatingParentAndChildQueriesRebindEveryKey() {
        val cache = SelectSqlTemplates()
        val dialect = SqlDialect.PostgreSql
        val names = mutableListOf(value, SqlExpr.Parameter(SqlParameter.Named("value@1")))
        val child = query.copy(where = SqlExpr.In(id, SqlInRightOperand.Values(names)))
        val parentSql = cache.render(query, dialect, mapOf("value" to 1)).sql
        val first = cache.render(child, dialect, mapOf("value" to 1, "value@1" to 2))
        assertSame(parentSql, cache.render(query, dialect, mapOf("value" to 3)).sql)
        val bindings = mapOf("value" to 3, "value@1" to 4)
        val next = cache.render(child, dialect, bindings)
        assertSame(first.sql, next.sql)
        // Syntax can supplement a suffixed name with its prefix. Validate the
        // raw cache against syntax, then check the exact positional JDBC contract.
        assertEquals(child.toRenderedSql(SqlRenderContext(dialect, bindings)), next)
        assertEquals(listOf<Any?>(3, 4), child.renderPreparedForCore(source, bindings).orderedParameters)

        // Both the order and number of placeholders affect the resulting SQL.
        names.reverse()
        assertEquals(child.toRenderedSql(SqlRenderContext(dialect, bindings)), cache.render(child, dialect, bindings))
        assertEquals(listOf<Any?>(4, 3), child.renderPreparedForCore(source, bindings).orderedParameters)
        names.removeAt(1)
        assertEquals(child.toRenderedSql(SqlRenderContext(dialect, bindings)), cache.render(child, dialect, bindings))
        assertEquals(listOf<Any?>(4), child.renderPreparedForCore(source, bindings).orderedParameters)
    }

    private fun renderMembership(values: List<Int>, expand: Boolean): com.kotlinorm.beans.parser.ParsedSql {
        val items = SqlInRightOperand.Values(listOf(value.copy(expandAsList = expand)))
        val membership = query.copy(where = SqlExpr.In(id, items))
        val rendered = membership.renderPreparedForCore(source, mapOf("value" to values))
        return NamedParameterUtils.parseSqlStatement(rendered.sql, rendered.parameters, rendered.listParameterOccurrences)
    }

    /**
     * A seek page keeps its SQL text across cursor values. Its bounds are part
     * of the cached shape, so changing the page size or adding an offset must
     * have exactly the same effect as a fresh dialect render.
     */
    @Test
    fun seekPageRebindsEachCursorWithoutReusingDifferentLimits() {
        val cache = SelectSqlTemplates()
        val seek = query.copy(
            where = SqlExpr.Binary(id, SqlBinaryOperator.GreaterThan, value),
            orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Asc)),
            limit = SqlLimit.limit(100)
        )
        for (dialect in listOf(SqlDialect.MySql, SqlDialect.PostgreSql)) {
            val first = cache.render(seek, dialect, mapOf("value" to 9000))
            val second = cache.render(seek.copy(limit = SqlLimit.limit(100)), dialect, mapOf("value" to 9100))
            assertSame(first.sql, second.sql)
            assertEquals(listOf<Any?>(9000), first.orderedParameters)
            assertEquals(listOf<Any?>(9100), second.orderedParameters)

            // Include a zero limit and a page with the original fetch size but a nonzero offset.
            for (bound in listOf(SqlLimit.limit(0), SqlLimit.limit(100), SqlLimit.limit(100, 3), null)) {
                val changed = seek.copy(limit = bound)
                val values = mapOf("value" to 9200)
                assertEquals(changed.toRenderedSql(SqlRenderContext(dialect, values)), cache.render(changed, dialect, values))
            }
        }
    }

    /** User expressions in a LIMIT must not displace a reusable fixed row count. */
    @Test
    fun arbitraryLimitExpressionsRemainOutsideTheTemplate() {
        val cache = SelectSqlTemplates()
        val fixed = query.copy(limit = SqlLimit.limit(10))
        val cold = cache.render(fixed, SqlDialect.MySql, mapOf("value" to 1))
        val bound = query.copy(limit = SqlLimit.limit(5).copy(offset = value))
        val values = mapOf("value" to 3)
        assertEquals(bound.toRenderedSql(SqlRenderContext(SqlDialect.MySql, values)), cache.render(bound, SqlDialect.MySql, values))
        assertSame(cold.sql, cache.render(fixed, SqlDialect.MySql, values).sql)
    }

    @Test
    fun literalsRawSqlAndPagingRemainDynamic() {
        for (number in 1..2) {
            assertMatchesSyntax(query.copy(limit = SqlLimit.limit(number)), SqlDialect.MySql)
            assertMatchesSyntax(query.copy(where = SqlExpr.UnsafeRaw("id = $number")), SqlDialect.Standard)
            val literal = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.StringLiteral("entry-$number"))
            assertMatchesSyntax(query.copy(where = literal), SqlDialect.Standard)
        }
    }

    /** Compare both the first and repeated render with a fresh syntax render for the current dialect. */
    private fun assertMatchesSyntax(statement: SqlQuery.Select, dialect: SqlDialect) {
        val values = mapOf("value" to 7)
        val expected = statement.toRenderedSql(SqlRenderContext(dialect, values))
        repeat(2) { assertEquals(expected, statement.renderWithDefaultContext(dialect, values)) }
    }

    /**
     * Four callers alternate dialects and IN widths across both cache slots.
     * Include a repeated parameter, a SQL NULL and a width beyond the snapshot
     * budget. Compare the full occurrence order and bindings to a cold render.
     */
    @Test
    fun concurrentMembershipChangesCannotReuseStaleBindings() {
        val executor = Executors.newFixedThreadPool(4)
        val cache = SelectSqlTemplates()
        try {
            val jobs = (1..4).map { worker ->
                executor.submit {
                    val dialect = if (worker % 2 == 0) SqlDialect.PostgreSql else SqlDialect.MySql
                    for (width in listOf(2, 100, 100, 257, 2)) {
                        val values = linkedMapOf<String, Any?>()
                        // The final placeholder deliberately repeats the first key.
                        val items = List(width) { index ->
                            val name = "id@" + index % (width - 1)
                            values[name] = if (index == 1) null else worker * 1000 + index
                            SqlExpr.Parameter(SqlParameter.Named(name))
                        }
                        val child = query.copy(where = SqlExpr.In(id, SqlInRightOperand.Values(items)))
                        val expected = child.toRenderedSql(SqlRenderContext(dialect, values))
                        assertEquals(expected, cache.render(child, dialect, values))
                    }
                }
            }
            jobs.forEach { it.get() }
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * Race two dialects and independent parameter maps. Replacing either cached entry
     * may cause a miss, but can never substitute another request's SQL or values.
     */
    @Test
    fun concurrentRequestsBindIndependentValues() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..32).map { number ->
                executor.submit {
                    val dialect = if (number % 2 == 0) SqlDialect.H2 else SqlDialect.MySql
                    val values = mapOf("value" to number)
                    val expected = query.toRenderedSql(SqlRenderContext(dialect, values))
                    assertEquals(expected, query.renderWithDefaultContext(dialect, values))
                }
            }
            tasks.forEach { it.get() }
        } finally {
            executor.shutdownNow()
        }
    }
}
