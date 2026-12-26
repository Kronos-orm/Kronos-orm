/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.database

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.beans.parser.OrderedSqlParameters
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.enums.DBType
import com.kotlinorm.functions.compiledNullaryProjection
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.SelectQueryCache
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
import com.kotlinorm.syntax.render.RenderedSql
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
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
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
     * Repeated parameter values must not force a new projection snapshot.
     * Replace each immutable list separately to verify that a later user edit
     * cannot turn a cached aggregate into a different SQL expression.
     */
    @Test
    fun onlySealedAggregateNodesSurviveByIdentity() {
        val item = compiledNullaryProjection("count", "cardinality")
        val function = item.expr as SqlExpr.Function
        val frozen = requireNotNull(query.copy(select = listOf(item)).physicalSnapshot())
        assertSame(item, frozen.select.single())
        val args = mutableListOf<SqlExpr>()
        val order = mutableListOf<SqlOrderingItem>()
        val within = mutableListOf<SqlOrderingItem>()
        val copies = listOf(function.copy(args = args), function.copy(orderBy = order), function.copy(withinGroup = within))
        val snapshots = copies.map { input ->
            val expression = SqlSelectItem.Expr(input)
            val snapshot = requireNotNull(query.copy(select = listOf(expression)).physicalSnapshot())
            val result = snapshot.select.single() as SqlSelectItem.Expr
            assertNotSame(input, result.expr)
            result.expr
        }
        args.add(id)
        order.add(SqlOrderingItem(id, SqlOrdering.Asc))
        within.add(SqlOrderingItem(id, SqlOrdering.Desc))
        snapshots.forEach { assertEquals(function, it) }
    }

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
     * Rotate through eight calls with five physical shapes. Both databases share
     * one cache, as they can in an application routed to different data sources.
     * Each hit must reuse the original SQL instance and bind only this call's inputs.
     */
    @Test
    fun rotatingReadsReuseEachDialectAndRebindTheCurrentArguments() {
        val cache = SelectSqlTemplates()
        val scalar = query.copy(where = SqlExpr.Between(id, value, SqlExpr.Parameter(SqlParameter.Named("end"))))
        val lookup = query.copy(select = query.select + SqlSelectItem.Expr(SqlExpr.Column("e", "name")))
        val membership = lookup.copy(where = SqlExpr.In(
            id, SqlInRightOperand.Values(listOf(value.copy(expandAsList = true)))
        ))
        val count = scalar.copy(select = listOf(countItem()), limit = SqlLimit.limit(1))
        val grouped = scalar.copy(
            select = query.select + countItem(),
            groupBy = SqlGroup(items = listOf(SqlGroupingItem.Expr(id))),
            orderBy = listOf(SqlOrderingItem(id, SqlOrdering.Asc))
        )
        val rotation = listOf(
            scalar to 1, scalar to 100, lookup to 1, lookup to 1,
            membership to 10, membership to 100, count to 100, grouped to 100
        )
        val dialects = listOf(SqlDialect.MySql, SqlDialect.PostgreSql)
        val originals = dialects.associateWith { dialect ->
            rotation.map { (statement, _) -> cache.render(statement, dialect, emptyMap()).sql }
        }

        // Change both the range and list widths without changing the list marker.
        repeat(3) { round ->
            for (dialect in dialects) {
                rotation.forEachIndexed { index, (statement, size) ->
                    val start = round * 100 + index
                    val argument: Any = if (statement === membership) List(size) { start + it } else start
                    val values = mapOf("value" to argument, "end" to start + size)
                    val hit = cache.render(statement.copy(), dialect, values)
                    assertSame(originals.getValue(dialect)[index], hit.sql)
                    assertEquals(statement.toRenderedSql(SqlRenderContext(dialect, values)), hit)
                }
            }
        }
    }

    /**
     * Follow the planner's immutable-object path and fill the two hot entries plus
     * every history slot. A hit must not promote the oldest entry, so the next new
     * shape evicts exactly that entry and does not disturb the next oldest one.
     */
    @Test
    fun displacedPlannerStatementsAreBoundedAndNotPromoted() {
        val cache = SelectSqlTemplates()
        val dialect = SqlDialect.PostgreSql
        val capacity = SELECT_TEMPLATE_HISTORY_SIZE + 2
        val statements = (1..capacity).map { size ->
            SelectQueryCache.assemble(
                true, null, query.select, query.from.single(), query.where, null, null,
                emptyList(), SqlLimit.limit(size), null
            )
        }
        val initial = statements.map { cache.render(it, dialect, mapOf("value" to 1)).sql }
        val values = mapOf("value" to 2)
        assertSame(initial.first(), cache.render(statements.first(), dialect, values).sql)

        // One more admitted template displaces the oldest. Held SQL references remain valid.
        cache.render(query.copy(limit = SqlLimit.limit(capacity + 1)), dialect, values)
        assertSame(initial[1], cache.render(statements[1], dialect, values).sql)
        val evicted = cache.render(statements.first(), dialect, values)
        assertNotSame(initial.first(), evicted.sql)
        assertEquals(statements.first().toRenderedSql(SqlRenderContext(dialect, values)), evicted)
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
     * predicate, literal argument or user-defined function. Check admission directly
     * because the history can retain a simple query even after both hot entries change.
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
            assertNull(changed.physicalSnapshot())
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

        // The history must reject a collision just like either hot slot.
        val previous = cache.render(statement, dialect, emptyMap())
        cache.render(query, dialect, emptyMap())
        cache.render(query.copy(limit = SqlLimit.limit(5)), dialect, emptyMap())
        assertEquals(collision, cache.render(statement, dialect, reserved))
        assertSame(previous.sql, cache.render(statement, dialect, emptyMap()).sql)
    }

    /**
     * The template tracks two logical positions. Only the first expands, even
     * when the caller registers them in reverse order or edits a prepared row.
     * An earlier query must retain the original list and JDBC parameter order.
     */
    @Test
    fun logicalOrderSurvivesWidthChangesAndPreparedRowEdits() {
        val members = SqlParameter.SlotRef("list_and_scalar", 0)
        val scalar = SqlParameter.SlotRef("list_and_scalar", 1)
        val membership = SqlExpr.In(id, SqlInRightOperand.Values(listOf(SqlExpr.Parameter(members, expandAsList = true))))
        val equality = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(scalar))
        val statement = query.copy(where = SqlExpr.Binary(membership, SqlBinaryOperator.And, equality))
        fun bindings(ids: List<Int?>) = SqlSlotBindings().apply {
            bind(scalar, SqlSlotBinding(9, null))
            bind(members, SqlSlotBinding(ids, null))
        }

        val initial = statement.renderForCore(source, emptyMap(), slotBindings = bindings(listOf(1, null, 3)))
        val slots = bindings(listOf(5))
        val next = statement.renderForCore(source, emptyMap(), slotBindings = slots)
        assertIs<UniqueParameterOrder>(next.parameterNames)
        assertEquals(setOf(0), next.listParameterOccurrences)
        val prepared = statement.renderPreparedForCore(source, next.parameters, slots.preparedFor(next))
        val names = prepared.parameterNames
        val live = prepared.parameters as MutableMap<String, Any?>
        live[names.first()] = listOf(6, 7)
        fun jdbc(row: RenderedSql) = NamedParameterUtils.parseSqlStatement(
            row.sql, row.parameters, row.listParameterOccurrences
        ).jdbcParamList.toList()
        assertEquals(listOf<Any?>(6, 7, 9), jdbc(prepared))
        assertEquals(listOf<Any?>(5, 9), jdbc(next))
        assertEquals(listOf<Any?>(1, null, 3, 9), jdbc(initial))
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
        assertIs<UniqueParameterOrder>(warm.parameterNames)
        assertEquals(listOf(slot), warm.slotOccurrences.map { it.slotRef })
    }

    /**
     * A JDBC layout may outlive a single checkout. A later execution must
     * read its own values, including edits performed after the SQL was parsed.
     * Custom list sets, path resolution and positional parameters retain the
     * full parser. Duplicate names in edited SQL are still bound in SQL order.
     */
    @Test
    @OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
    fun scalarLayoutPreservesRewrittenSqlAndSnapshotOwnership() {
        val key = SqlParameter.SlotRef("read", 0)
        val stmt = query.copy(where = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(key)))
        fun task(value: Int?): KronosAtomicQueryTask {
            val bindings = SqlSlotBindings().apply { bind(key, SqlSlotBinding(value, null)) }
            val row = stmt.renderForCore(source, emptyMap(), slotBindings = bindings)
            return KronosAtomicQueryTask(
                row.sql, row.parameters, targetType = typeOf<Int>(), listParameterOccurrences = row.listParameterOccurrences
            )
        }
        val first = task(null)
        val second = task(27)
        val layout = assertNotNull(NamedParameterUtils.jdbcLayout(first))
        assertSame(layout, NamedParameterUtils.jdbcLayout(second))
        assertEquals(first.parsed().jdbcSql, layout.jdbcSql)
        assertEquals(first.parsed().jdbcParameterNames, layout.names)
        layout.values(first.paramMap)[0] = 100
        assertNull(layout.values(first.paramMap).single())
        assertEquals(27, layout.values(second.paramMap).single())

        val name = layout.names.single()
        val changed = second.copy(sql = "SELECT :other, :$name, :other")
        val reordered = assertNotNull(NamedParameterUtils.jdbcLayout(changed))
        val edited = changed.paramMap as MutableMap<String, Any?>
        edited["other"] = 31
        assertEquals(listOf<Any?>(31, 27, 31), reordered.values(edited).toList())
        assertEquals(changed.parsed().jdbcSql, reordered.jdbcSql)
        assertNull(NamedParameterUtils.jdbcLayout(second.copy(sql = "SELECT :nested.value")))
        assertNull(NamedParameterUtils.jdbcLayout(second.copy(sql = "SELECT :other, ?")))
        assertNull(NamedParameterUtils.jdbcLayout(second.copy(listParameterOccurrences = mutableSetOf())))
        assertNull(NamedParameterUtils.jdbcLayout(second.copy(listParameterOccurrences = setOf(0))))
        assertNull(NamedParameterUtils.jdbcLayout(second.copy(paramMap = mapOf(name to 7))))
    }

    /**
     * Register the upper bound first to ensure values follow SQL order even on a hit.
     * Re-render a prepared row before any mutation and then verify both SQL rewrites
     * and edits through a live map view remain visible to the JDBC parser.
     */
    @Test
    @OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
    fun cachedScalarSelectUsesCurrentBindingsAndHonorsHooks() {
        val low = SqlParameter.SlotRef("select_bounds", 0)
        val high = SqlParameter.SlotRef("select_bounds", 1)
        val statement = query.copy(where = SqlExpr.Between(id, SqlExpr.Parameter(low), SqlExpr.Parameter(high)))
        fun bounds(start: Int?, end: Int) = SqlSlotBindings().apply {
            bind(high, SqlSlotBinding(end, null))
            bind(low, SqlSlotBinding(start, null))
        }

        val cold = statement.renderForCore(source, emptyMap(), slotBindings = bounds(1, 2))
        assertIs<OrderedSqlParameters>(cold.parameters)
        val slots = bounds(null, 4)
        val warm = statement.renderForCore(source, emptyMap(), slotBindings = slots)
        val indexed = assertIs<OrderedSqlParameters>(warm.parameters)
        val names = warm.parameterNames
        assertEquals(listOf<Any?>(1, 2), cold.orderedParameters)
        assertEquals(listOf<Any?>(null, 4), indexed.copyValuesInOrder(names)?.toList())

        // The JDBC caller owns its copy, and a subsequent prepared render owns a separate row.
        val task = KronosAtomicQueryTask(warm.sql, warm.parameters, targetType = typeOf<Int>())
        assertEquals(names, task.parsed().jdbcParameterNames)
        task.parsed().jdbcParamList[0] = 99
        assertEquals(listOf<Any?>(null, 4), task.parsed().jdbcParamList.toList())
        val prepared = statement.renderPreparedForCore(source, warm.parameters, slots.preparedFor(warm))
        assertEquals(warm.sql, prepared.sql)
        assertEquals(listOf<Any?>(null, 4), prepared.orderedParameters)
        assertEquals(listOf<Any?>(null, 4), indexed.copyValuesInOrder(names)?.toList())

        // Reordering or repeating a placeholder invalidates positional copying.
        val hooked = KronosAtomicQueryTask(prepared.sql, prepared.parameters, targetType = typeOf<Int>())
        val original = hooked.parsed()
        hooked.sql = "SELECT :${names[1]}, :${names[0]}"
        assertEquals(listOf<Any?>(4, null), hooked.parsed().jdbcParamList.toList())
        hooked.sql += ", :${names[1]}"
        assertEquals(listOf<Any?>(4, null, 4), hooked.parsed().jdbcParamList.toList())
        val editable = hooked.paramMap as MutableMap<String, Any?>
        editable.entries.first().setValue(3)
        assertNull(assertIs<OrderedSqlParameters>(editable).copyValuesInOrder(names))
        assertEquals(listOf<Any?>(3, 4), original.jdbcParamList.toList())
        assertEquals(listOf<Any?>(null, 4), warm.orderedParameters)
    }

    /**
     * A prepared SELECT can become part of a larger query. A hook replacing a generated
     * key with an ordinary one leaves the size unchanged but must not hide the new name.
     */
    @Test
    fun preparedSelectKeepsReplacementNames() {
        val key = SqlParameter.SlotRef("prepared_select", 0)
        val bound = SqlExpr.Parameter(key)
        val slots = SqlSlotBindings().apply { bind(key, SqlSlotBinding(5, null)) }
        val original = query.copy(where = SqlExpr.Binary(id, SqlBinaryOperator.Equal, bound))
        val rendered = original.renderForCore(source, emptyMap(), slotBindings = slots)
        val prepared = slots.preparedFor(rendered)

        // Preserve the original slot while reusing its old map for a new upper bound.
        val editable = rendered.parameters as MutableMap<String, Any?>
        editable.remove(rendered.parameterNames.single())
        editable["value"] = 9
        val range = query.copy(where = SqlExpr.Between(id, bound, value))
        val mixed = range.renderPreparedForCore(source, editable, prepared)
        assertEquals(listOf<Any?>(5, 9), mixed.orderedParameters)
    }

    /**
     * A repeated call site can supply distinct values in a single query. Mixed named
     * and compiled parameters also require ordinary lookup, regardless of which
     * statement occupies the most recent template.
     */
    @Test
    fun repeatedAndMixedSlotsPreserveAllSelectOccurrences() {
        val slot = SqlParameter.SlotRef("repeated_select_bounds", 0)
        val bound = SqlExpr.Parameter(slot)
        val repeated = query.copy(where = SqlExpr.Between(id, bound, bound))
        val mixed = query.copy(where = SqlExpr.Between(id, value, bound))
        repeat(2) { start ->
            val slots = SqlSlotBindings()
            slots.bind(slot, SqlSlotBinding(start + 1, null))
            val named = mixed.renderForCore(source, mapOf("value" to start), slotBindings = slots)
            assertFalse(named.parameters is OrderedSqlParameters)
            assertEquals(listOf<Any?>(start, start + 1), named.orderedParameters)

            // The same key occurs twice in the AST, but represents two values.
            slots.bind(slot, SqlSlotBinding(start + 2, null))
            val pair = repeated.renderForCore(source, emptyMap(), slotBindings = slots)
            assertFalse(pair.parameters is OrderedSqlParameters)
            assertEquals(listOf<Any?>(start + 1, start + 2), pair.orderedParameters)
        }
    }

    /**
     * Keep a frozen projection leaf by identity in a detached outer list. Even if
     * the column is frozen, an equal expression or source inside alias metadata can
     * still contain caller-owned identifiers and must be detached independently.
     */
    @Test
    fun defaultProjectionSharesOnlyFrozenColumnMetadata() {
        val column = snapshotColumn(null, "id")
        val origin = SqlSelectItemSource(columnName = "id", identifier = column.identifier)
        val metadata = SqlSelectItemAliasMetadata("id", column, SqlSelectItemSourceScope.Source, origin)
        val item = SqlSelectItem.Expr(column, metadata = metadata)
        val items = mutableListOf(item)
        val projection = query.copy(select = items)
        val frozen = assertNotNull(projection.physicalSnapshot())
        assertSame(item, frozen.select.single())

        // Give each metadata path an independent list with the same initial spelling.
        val parts = mutableListOf("id")
        val labels = mutableListOf("id")
        items[0] = item.copy(metadata = metadata.copy(expression = column.copy(identifier = SqlIdentifier(parts))))
        val detachedExpression = assertNotNull(projection.physicalSnapshot())
        parts[0] = "code"
        assertEquals(item, detachedExpression.select.single())

        items[0] = item.copy(metadata = metadata.copy(source = origin.copy(identifier = SqlIdentifier(labels))))
        val detached = assertNotNull(projection.physicalSnapshot())
        labels[0] = "name"
        assertEquals(item, detached.select.single())
        assertEquals(item, frozen.select.single())
        assertNotEquals(projection, detached)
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
        // Force the original into history, then replace a caller-owned part with a hash collision.
        cache.render(query, SqlDialect.MySql, emptyMap())
        cache.render(query.copy(limit = SqlLimit.limit(1)), SqlDialect.MySql, emptyMap())
        assertEquals("Aa".hashCode(), "BB".hashCode())
        parts[1] = "BB"
        val after = cache.render(projection, SqlDialect.MySql, emptyMap())
        assertNotEquals(before.sql, after.sql)
        assertEquals(projection.toRenderedSql(SqlRenderContext(SqlDialect.MySql)), after)
        parts[1] = "Aa"
        assertSame(before.sql, cache.render(projection, SqlDialect.MySql, emptyMap()).sql)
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

    /**
     * A map can observe every read, and field lookup may mutate that map before
     * conversion. Both a cold and a warm render must read each input once, in SQL
     * order, and finish the snapshot before looking up even the first field.
     */
    @Test
    fun namedSelectSnapshotsInputsBeforeConversion() {
        val range = query.copy(where = SqlExpr.Between(id, value, SqlExpr.Parameter(SqlParameter.Named("end"))))
        val backing = mutableMapOf<String, Any?>()
        val reads = mutableListOf<String>()
        val inputs = object : Map<String, Any?> by backing {
            override fun get(key: String): Any? {
                reads.add(key)
                return backing[key]
            }
        }
        val fields = object : Map<String, Field> by emptyMap() {
            override fun get(key: String): Field? {
                backing["end"] = -1
                return null
            }
        }

        for (start in 1..2) {
            reads.clear()
            backing["end"] = start + 7
            backing["value"] = start
            val row = SqlManager.renderStatement(source, range, inputs, fields)
            assertEquals(listOf("value", "end"), reads)
            assertEquals(-1, backing["end"])
            assertEquals(listOf<Any?>(start, start + 7), row.orderedParameters)
        }
    }

    /**
     * Warm a distinct two-key layout. A prepared row retains SQL NULL, even when
     * input order is reversed. A hook can subsequently edit both SQL and map entries
     * without changing a previous row, the next render or its shared key order.
     */
    @Test
    @OptIn(com.kotlinorm.annotations.InternalKronosApi::class)
    fun namedSelectKeepsJdbcOrderAndMutableViews() {
        val range = query.copy(where = SqlExpr.Between(id, value, SqlExpr.Parameter(SqlParameter.Named("upper"))))
        // An isolated cache proves eligibility even if other tests evict the global entry.
        val cache = SelectSqlTemplates()
        cache.render(range, source.sqlDialect, emptyMap())
        val layout = cache.render(range, source.sqlDialect, emptyMap(), deferNamedInputs = true)
        assertIs<UniqueParameterOrder>(layout.parameterNames)
        assertEquals(emptyMap(), layout.parameters)
        val first = range.renderPreparedForCore(source, mapOf("value" to 1, "upper" to 2))
        val next = range.renderPreparedForCore(source, mapOf("upper" to 4, "value" to null))
        val task = KronosAtomicQueryTask(next.sql, next.parameters, targetType = typeOf<Int>())
        val names = task.parsed().jdbcParameterNames
        assertEquals(listOf("value", "upper"), names)
        assertEquals(listOf<Any?>(null, 4), task.parsed().jdbcParamList.toList())

        // The placeholder order in the new SQL supersedes the order captured by the template.
        task.sql = "SELECT :upper, :value, :upper"
        val edited = task.parsed()
        val editable = task.paramMap as MutableMap<String, Any?>
        editable.entries.first().setValue(3)
        assertEquals(listOf<Any?>(4, 3, 4), edited.jdbcParamList.toList())
        assertEquals(listOf<Any?>(1, 2), first.orderedParameters)
        val last = range.renderPreparedForCore(source, mapOf("value" to 5, "upper" to 6))
        assertEquals(listOf<Any?>(5, 6), last.orderedParameters)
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

    /**
     * Named IN uses a single logical position even as its width changes.
     * A second, non-expanding parameter must remain last after each expansion.
     */
    @Test
    fun namedMembershipKeepsFreshWidthsOnTemplateHits() {
        val items = SqlInRightOperand.Values(listOf(value.copy(expandAsList = true)))
        val end = SqlExpr.Binary(id, SqlBinaryOperator.LessThan, SqlExpr.Parameter(SqlParameter.Named("end")))
        val statement = query.copy(where = SqlExpr.Binary(SqlExpr.In(id, items), SqlBinaryOperator.And, end))
        val cache = SelectSqlTemplates()
        cache.render(statement, source.sqlDialect, mapOf("value" to listOf(1, 3), "end" to 4))
        val layout = cache.render(statement, source.sqlDialect, emptyMap(), deferNamedInputs = true)
        assertIs<UniqueParameterOrder>(layout.parameterNames)
        for (ids in listOf(listOf(1, 3), listOf(2), listOf(5, null, 7))) {
            val row = statement.renderForCore(source, mapOf("end" to 12, "value" to ids))
            val parsed = NamedParameterUtils.parseSqlStatement(row.sql, row.parameters, row.listParameterOccurrences)
            assertEquals(ids + 12, parsed.jdbcParamList.toList())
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
     * Four callers alternate dialects and IN widths across hot and displaced entries.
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
