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
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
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

    /** Build the same aggregate metadata used by count().alias("total") in a compiled select. */
    private fun countItem(args: List<SqlExpr> = emptyList()): SqlSelectItem.Expr {
        val count = SqlExpr.Function(SqlIdentifier.of("COUNT"), args = args, builtinFunction = SqlBuiltinFunction.Count)
        val label = SqlSelectItemAliasMetadata("total", count, SqlSelectItemSourceScope.Aggregate)
        return SqlSelectItem.Expr(count, "total", label)
    }

    /**
     * Exercise both the single-result COUNT(*) path and the grouped, ordered variant.
     * Each invocation uses different parameter values. The two shapes must coexist
     * without retaining those values or dropping the explicit first-row bound.
     */
    @Test
    fun plainAndGroupedCountsReuseSeparateTemplates() {
        val count = query.copy(select = listOf(countItem()), limit = SqlLimit.limit(1))
        val grouped = query.copy(
            select = query.select + countItem(),
            groupBy = SqlGroup(items = listOf(SqlGroupingItem.Expr(id))),
            orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Asc))
        )
        for (dialect in listOf(SqlDialect.MySql, SqlDialect.PostgreSql)) {
            val cache = SelectSqlTemplates()
            val first = mapOf("value" to 1)
            val second = mapOf("value" to 2)
            val plainSql = cache.render(count, dialect, first).sql
            val groupedSql = cache.render(grouped, dialect, first).sql
            // Compare the whole result including positional names, values and list flags.
            for ((statement, sql) in listOf(count to plainSql, grouped to groupedSql)) {
                val warm = cache.render(statement.copy(), dialect, second)
                assertSame(sql, warm.sql)
                assertEquals(statement.toRenderedSql(SqlRenderContext(dialect, second)), warm)
            }
        }
    }

    /**
     * Mutable function arguments and grouping keys may change independently after
     * publication. Changing either list must invalidate the original query, even
     * when the other list still refers to the original identifier.
     */
    @Test
    fun mutationsCannotChangePublishedAggregates() {
        val args = mutableListOf<SqlExpr>(id)
        val groups = mutableListOf(SqlGroupingItem.Expr(id))
        val statement = query.copy(select = listOf(countItem(args)), groupBy = SqlGroup(items = groups))
        val cache = SelectSqlTemplates()
        val dialect = SqlDialect.MySql
        val values = mapOf("value" to 3)
        val original = cache.render(statement, dialect, values)
        assertSame(original.sql, cache.render(statement, dialect, values).sql)
        // A caller can change COUNT(id) without changing GROUP BY id.
        args[0] = SqlExpr.Column("e", "score")
        val changed = cache.render(statement, dialect, values)
        assertNotEquals(original.sql, changed.sql)
        assertEquals(statement.toRenderedSql(SqlRenderContext(dialect, values)), changed)
        groups[0] = SqlGroupingItem.Expr(args[0])
        val regrouped = cache.render(statement, dialect, values)
        assertNotEquals(changed.sql, regrouped.sql)
        assertEquals(statement.toRenderedSql(SqlRenderContext(dialect, values)), regrouped)
    }

    /**
     * A shared simple aggregate must not admit an expression with an untracked
     * predicate, literal argument or user-defined function. Two unsupported renders
     * would evict both entries if they were incorrectly treated as cacheable.
     */
    @Test
    fun complexAggregatesDoNotDisplaceSimpleQueries() {
        val cache = SelectSqlTemplates()
        val dialect = SqlDialect.PostgreSql
        val values = mapOf("value" to 4)
        val count = countItem().expr as SqlExpr.Function
        val statement = query.copy(select = listOf(countItem()))
        val original = cache.render(statement, dialect, values)
        val variants = listOf(
            count.copy(filter = query.where),
            count.copy(args = listOf(SqlExpr.NumberLiteral("1"))),
            count.copy(name = SqlIdentifier.of("my_count"), builtinFunction = null)
        )
        for (function in variants) {
            val changed = query.copy(select = listOf(SqlSelectItem.Expr(function)))
            val expected = changed.toRenderedSql(SqlRenderContext(dialect, values))
            assertEquals(expected, cache.render(changed, dialect, values))
        }
        assertSame(original.sql, cache.render(statement, dialect, values).sql)
    }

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

    /** A cold or warm template must never inherit another call's slot-name reservation. */
    @Test
    fun reservedParameterNamesDoNotLeakAcrossTemplateHits() {
        val slot = SqlParameter.SlotRef("same_site", 0)
        val statement = query.copy(where = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(slot)))
        val dialect = SqlDialect.MySql
        val normal = statement.toRenderedSql(SqlRenderContext(dialect))
        val reserved = mapOf(normal.slotOccurrences.single().parameterName to 42)
        val collision = statement.toRenderedSql(SqlRenderContext(dialect, reserved))
        assertNotEquals(normal.sql, collision.sql)
        val cache = SelectSqlTemplates()
        repeat(2) {
            assertEquals(collision, cache.render(statement, dialect, reserved))
            assertEquals(normal, cache.render(statement, dialect, emptyMap()))
        }
    }

    /** Cached templates retain compiled slot references and expansion positions per occurrence. */
    @Test
    fun compiledSlotsSurviveSelectTemplateCacheHits() {
        val slot = SqlParameter.SlotRef("select_template_slots", 3)
        val statement = query.copy(
            where = SqlExpr.In(
                id,
                SqlInRightOperand.Values(listOf(SqlExpr.Parameter(slot, expandAsList = true)))
            )
        )
        val cache = SelectSqlTemplates()
        val first = cache.render(statement, SqlDialect.MySql, emptyMap())
        val warm = cache.render(statement.copy(), SqlDialect.MySql, emptyMap())

        assertSame(first.sql, warm.sql)
        assertEquals(first.slotOccurrences, warm.slotOccurrences)
        assertEquals(first.listParameterOccurrences, warm.listParameterOccurrences)
        assertEquals(first.parameterLayoutComplete, warm.parameterLayoutComplete)
        assertEquals(setOf(0), warm.listParameterOccurrences)
        assertEquals(listOf(slot), warm.slotOccurrences.map { it.slotRef })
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
     * A suffixed parameter alone has no base binding. Compare it with a two-ended
     * range to exercise both lexical filtering and reuse of the converted map.
     * Reversing the range preserves SQL order even when the input map is unchanged.
     */
    @Test
    fun suffixedBoundsKeepOnlyReferencedKeysAndFollowSqlOrder() {
        val high = SqlExpr.Parameter(SqlParameter.Named("value@1"))
        val upperOnly = query.copy(where = SqlExpr.Binary(id, SqlBinaryOperator.LessThan, high))
        val reversed = query.copy(where = SqlExpr.Between(id, high, value))
        for (n in 1..2) {
            val values = mapOf("value" to n, "value@1" to n + 10)
            val upper = upperOnly.renderForCore(source, values)
            assertEquals(setOf("value@1"), upper.parameters.keys)
            assertEquals(listOf<Any?>(n + 10), upper.orderedParameters)
            // The same keys in a different order still require the lexical order.
            val range = reversed.renderForCore(source, values)
            assertEquals(listOf("value@1", "value"), range.parameterNames)
            assertEquals(listOf<Any?>(n + 10, n), range.orderedParameters)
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
