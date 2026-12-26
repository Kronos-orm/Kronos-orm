package com.kotlinorm.orm.sql

import com.kotlinorm.Kronos
import com.kotlinorm.beans.dsl.CompiledSqlSlotOccurrenceMismatchException
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.UnboundCompiledSqlSlotException
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.database.renderForCore
import com.kotlinorm.database.renderPreparedForCore
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.ValueCodecDirection
import com.kotlinorm.interfaces.valueCodec
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.render.RenderedSql
import com.kotlinorm.syntax.render.RenderedSqlSlotOccurrence
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSetOperator
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SqlSlotCompositionTest {
    /**
     * A SET slot after two WHERE bounds can later acquire more siblings or be
     * overwritten. Neither mutation may escape into an already detached plan.
     */
    @Test
    fun extendingOrReplacingAnAssignmentPreservesDetachedScopes() {
        val slots = List(8) { SqlParameter.SlotRef("write", it) }
        val builder = SqlSlotBindings()
        for (index in 0..2) builder.bind(slots[index], SqlSlotBinding(index, null))
        val narrow = builder.detachedCopy()
        builder.replace(slots[2], SqlSlotBinding(null, null))
        for (index in 3 until slots.size) builder.bind(slots[index], SqlSlotBinding(index, null))
        val wide = builder.detachedCopy()
        builder.replace(slots[2], SqlSlotBinding(20, null))
        builder.replace(slots[3], SqlSlotBinding(30, null))
        builder.clear()

        assertEquals(slots.take(3), narrow.snapshot().keys.toList())
        assertEquals(2, narrow.binding(slots[2], 0).value)
        assertEquals(slots, wide.snapshot().keys.toList())
        assertEquals(null, wide.binding(slots[2], 0).value)
        assertEquals(3, wide.binding(slots[3], 0).value)
    }

    /**
     * An embedded query can claim both local positions before a new parameter arrives.
     * Import a second copy in reverse SQL order, then change the original and the parent.
     * The detached plan must still deliver each value at its rendered placeholder.
     */
    @Test
    fun repeatedSubqueriesRetainTheirOwnRangesAcrossTheInlineBoundary() {
        val low = SqlParameter.SlotRef("snapshotRange", 0)
        val high = low.copy(slotId = 1)
        val bounds = SqlSlotBindings().apply {
            bind(low, SqlSlotBinding(10, null))
            bind(high, SqlSlotBinding(11, null))
            bind(low, SqlSlotBinding(12, null))
        }
        val template = SqlQuery.Select(select = listOf(low, high, low).map {
            SqlSelectItem.Expr(SqlExpr.Parameter(it))
        })
        val parent = SqlSlotBindings()
        val right = parent.importQuery(template, bounds)
        assertSame(template, right)
        bounds.replace(low, SqlSlotBinding(20, null))
        bounds.replace(high, SqlSlotBinding(21, null))
        bounds.bind(low, SqlSlotBinding(22, null))
        val left = parent.importQuery(template, bounds)
        val plan = parent.detachedCopy()
        parent.clear()
        bounds.clear()
        val statement = SqlQuery.Set(left, SqlSetOperator.Union(), right)
        val rendered = statement.renderForCore(SampleMysqlJdbcWrapper(), emptyMap(), slotBindings = plan)
        assertEquals(listOf(20, 21, 22, 10, 11, 12), rendered.orderedParameters)
        assertEquals(listOf(0, 1, 2, 3), plan.snapshot().keys.map { it.slotId })
    }

    /**
     * SQL NULL is a binding, even in the first position. Merging a scope into itself
     * should duplicate each occurrence exactly once across the two inline entries and tail.
     */
    @Test
    fun nullableAndRepeatedSlotsSurviveSelfMergeAndReplacement() {
        val slots = List(4) { SqlParameter.SlotRef("self", it) }
        val bindings = SqlSlotBindings()
        slots.forEachIndexed { i, slot -> bindings.bind(slot, SqlSlotBinding(i.takeUnless { it == 0 }, null)) }
        slots.forEachIndexed { i, slot -> bindings.bind(slot, SqlSlotBinding(i + 10, null)) }
        bindings.merge(bindings)
        val before = bindings.snapshot()
        bindings.replaceWith(bindings)
        for ((index, slot) in slots.withIndex()) {
            val values = listOf(index.takeUnless { it == 0 }, index + 10)
            assertEquals<List<Any?>>(values + values, before.getValue(slot).map { it.value })
            assertEquals(index + 10, bindings.snapshot().getValue(slot).single().value)
        }
        bindings.clear()
        assertTrue(bindings.isEmpty)
        assertEquals(slots.first(), bindings.availableSlot(slots.first()))
    }

    /**
     * Repeated slots must survive both a planner snapshot and a collision rebase.
     * Neither an assignment nor a later append may edit an already detached plan.
     */
    @Test
    fun repeatedValuesAreDetachedOnlyWhenImportingTheirScope() {
        val slot = SqlParameter.SlotRef("repeated_range", 0)
        val source = SqlSlotBindings()
        for (n in 1..3) source.bind(slot, SqlSlotBinding(n, null))
        val copy = source.detachedCopy()
        val renamed = copy.importSlots(source).getValue(slot)
        source.replace(slot, SqlSlotBinding(4, null))
        copy.bind(slot, SqlSlotBinding(5, null))
        assertEquals(listOf<Any?>(1, 2, 3, 5), copy.snapshot().getValue(slot).map { it.value })
        assertEquals(listOf<Any?>(1, 2, 3), copy.snapshot().getValue(renamed).map { it.value })
        source.replaceWith(copy)
        assertEquals(5, source.binding(slot, 0).value)
        assertEquals(3, source.binding(renamed, 0).value)
        source.clear()
        assertEquals(emptyMap(), source.snapshot())
    }

    /** Matching totals are insufficient when the SQL uses one slot twice and drops a second. */
    @Test
    fun duplicateOccurrenceCannotHideAnotherSlot() {
        val first = SqlParameter.SlotRef("repeated", 0)
        val second = SqlParameter.SlotRef("omitted", 0)
        val slots = SqlSlotBindings().apply {
            bind(first, SqlSlotBinding(5, field = null))
            bind(second, SqlSlotBinding(7, field = null))
        }
        val query = SqlQuery.Select(select = List(2) { SqlSelectItem.Expr(SqlExpr.Parameter(first)) })
        assertFailsWith<CompiledSqlSlotOccurrenceMismatchException> {
            query.renderForCore(SampleMysqlJdbcWrapper(), emptyMap(), slotBindings = slots)
        }
    }

    /** A parent statement can combine one local slot with a nested scope using the same slot id. */
    @Test
    fun nestedScopeMergeBindsEachFinalSqlOccurrenceToItsExecutionValue() {
        val slot = SqlParameter.SlotRef("nested_scope_merge_test", 0)
        val outer = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(11, field = null, sourceType = typeOf<Int>()))
        }
        val nested = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(22, field = null, sourceType = typeOf<Int>()))
        }
        outer.merge(nested)

        val statement = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.Parameter(slot)),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot))
            )
        )
        val rendered = statement.renderForCore(
            SampleMysqlJdbcWrapper(),
            emptyMap(),
            slotBindings = outer
        )

        assertEquals(listOf(11, 22), rendered.orderedParameters)
        assertEquals(2, rendered.slotOccurrences.size)
    }

    /** A stale or out-of-scope merge must not silently leave runtime values unused. */
    @Test
    fun mergedScopeBindingCountMustMatchFinalRenderedOccurrences() {
        val slot = SqlParameter.SlotRef("stale_scope_merge_test", 0)
        val outer = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(11, field = null, sourceType = typeOf<Int>()))
        }
        val nested = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(22, field = null, sourceType = typeOf<Int>()))
            bind(slot, SqlSlotBinding(33, field = null, sourceType = typeOf<Int>()))
        }
        outer.merge(nested)
        val statement = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.Parameter(slot)),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot))
            )
        )

        val error = assertFailsWith<CompiledSqlSlotOccurrenceMismatchException> {
            statement.renderForCore(SampleMysqlJdbcWrapper(), emptyMap(), slotBindings = outer)
        }

        assertEquals(slot, error.slot)
        assertEquals(2, error.occurrenceCount)
        assertEquals(3, error.bindingCount)
    }

    /** Registration order is ORDER, WHERE, SELECT. SQL evaluates the placeholders in reverse. */
    @Test
    fun repeatedSiteSurvivesClauseReorderingAndPreparedRendering() {
        val slot = SqlParameter.SlotRef("reused", 0)
        val leaf = SqlExpr.Parameter(slot)
        val child = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(leaf)))
        fun values(value: Int) = SqlSlotBindings().apply {
            bind(slot, SqlSlotBinding(value, null))
        }

        // The same child instance can appear in separate plans without inheriting prior values.
        val builder = values(30)
        repeat(2) { iteration ->
            val plan = builder.detachedCopy()
            val predicate = plan.importExpression(leaf, values(20 + iteration))
            val projection = plan.importQuery(child, values(10 + iteration))
            val query = SqlQuery.Select(
                select = listOf(SqlSelectItem.Expr(SqlExpr.Subquery(projection))),
                where = predicate,
                orderBy = listOf(SqlOrderingItem(leaf))
            )
            val db = SampleMysqlJdbcWrapper()
            val rendered = query.renderForCore(db, emptyMap(), slotBindings = plan)
            assertEquals(listOf(10 + iteration, 20 + iteration, 30), rendered.orderedParameters)
            val again = query.renderPreparedForCore(db, rendered.parameters, plan.preparedFor(rendered))
            assertEquals(rendered.orderedParameters, again.orderedParameters)
        }
        assertEquals(1, builder.snapshot().size)
        assertSame(child, SqlSlotBindings().importQuery(child, values(40)))
    }

    /** A repeated ordinal must not let the same binding masquerade as two different values. */
    @Test
    fun duplicateOrdinalIsRejectedBeforeConversion() {
        val key = SqlParameter.SlotRef("twice", 0)
        val bindings = SqlSlotBindings()
        bindings.bind(key, SqlSlotBinding(1, null))
        bindings.bind(key, SqlSlotBinding(2, null))
        val first = RenderedSqlSlotOccurrence("one", key, 0)
        assertFailsWith<IllegalStateException> {
            bindings.validateOccurrences(listOf(first, first.copy(parameterName = "two")))
        }
    }

    /**
     * Importing a repeated subtree into a SET clause must reserve a distinct
     * key. The renderer may then consume the two keys in either order.
     */
    @Test
    fun reversedDistinctSlotsKeepNullAndRejectDuplicateLayoutKeys() {
        val slot = SqlParameter.SlotRef("bound", 0)
        val bindings = SqlSlotBindings()
        val first = bindings.bindDistinct(slot, SqlSlotBinding(null, null))
        val second = bindings.bindDistinct(slot.copy(), SqlSlotBinding(42, null))
        val a = RenderedSqlSlotOccurrence("a", first.copy(), 0)
        val b = RenderedSqlSlotOccurrence("b", second.copy(), 0)

        bindings.validateOccurrences(listOf(b, a), uniqueLayout = true)
        assertEquals(42, bindings.binding(b.slotRef, 0).value)
        assertEquals(null, bindings.binding(a.slotRef, 0).value)
        assertFailsWith<IllegalStateException> {
            bindings.validateOccurrences(listOf(a, a.copy(parameterName = "b")), uniqueLayout = true)
        }
    }

    /**
     * A cached layout can have the right length and still refer to a different query.
     * Reject a missing id, an unexpected id and an invalid ordinal before binding.
     */
    @Test
    fun staleLayoutsIdentifyMissingAndUnexpectedSlots() {
        val first = RenderedSqlSlotOccurrence("first", SqlParameter.SlotRef("page", 0), 0)
        val last = RenderedSqlSlotOccurrence("last", SqlParameter.SlotRef("page", 1), 0)
        val extra = RenderedSqlSlotOccurrence("extra", SqlParameter.SlotRef("other", 0), 0)
        val bindings = SqlSlotBindings().apply {
            bind(first.slotRef, SqlSlotBinding(10, null))
            bind(last.slotRef, SqlSlotBinding(20, null))
        }

        val missing = assertFailsWith<CompiledSqlSlotOccurrenceMismatchException> {
            bindings.validateOccurrences(listOf(first, extra), uniqueLayout = true)
        }
        assertEquals(last.slotRef, missing.slot)
        assertEquals(0, missing.occurrenceCount)
        assertEquals(1, missing.bindingCount)

        val unexpected = assertFailsWith<CompiledSqlSlotOccurrenceMismatchException> {
            bindings.validateOccurrences(listOf(first, last, extra))
        }
        assertEquals(extra.slotRef, unexpected.slot)
        assertEquals(1, unexpected.occurrenceCount)
        assertEquals(0, unexpected.bindingCount)
        assertFailsWith<IllegalStateException> {
            bindings.validateOccurrences(listOf(first.copy(occurrenceIndex = 1), last))
        }
        assertFailsWith<IllegalStateException> {
            bindings.validateOccurrences(listOf(first, first.copy(parameterName = "last")))
        }
    }

    /**
     * Rebasing two overlapping scopes must never allocate a negative id or overwrite
     * the parent's low slots. Repeated values follow the remapped child, in order.
     */
    @Test
    fun nestedSlotsWrapPastTheLargestIdWithoutAliasingTheParent() {
        val end = SqlParameter.SlotRef("nested", Int.MAX_VALUE)
        val start = end.copy(slotId = 0)
        val parent = SqlSlotBindings().apply {
            bind(end, SqlSlotBinding(1, null))
            bind(start, SqlSlotBinding(2, null))
        }
        val child = SqlSlotBindings().apply {
            bind(end, SqlSlotBinding(3, null))
            bind(end, SqlSlotBinding(null, null))
            bind(start, SqlSlotBinding(4, null))
        }
        val changes = parent.importSlots(child)
        assertEquals(end.copy(slotId = 1), changes.getValue(end))
        assertEquals(end.copy(slotId = 2), changes.getValue(start))
        assertEquals(1, parent.binding(end, 0).value)
        assertEquals(2, parent.binding(start, 0).value)
        assertEquals(3, parent.binding(changes.getValue(end), 0).value)
        assertEquals(null, parent.binding(changes.getValue(end), 1).value)
        assertEquals(4, parent.binding(changes.getValue(start), 0).value)
        assertFailsWith<UnboundCompiledSqlSlotException> { parent.binding(changes.getValue(start), 1) }
        assertFailsWith<IllegalArgumentException> { parent.importSlots(parent) }
    }

    /**
     * A wrapped, prepared query must retain the names of already converted parameters.
     * Importing a second prepared query must not mutate the first query's name set.
     */
    @Test
    fun importedPreparedNamesRemainLocalToTheCombinedQuery() {
        val key = SqlParameter.SlotRef("wrapped", 0)
        fun prepared(name: String, value: Int) = SqlSlotBindings().preparedFor(
            RenderedSql(
                sql = "SELECT :$name",
                parameters = mapOf(name to value),
                slotOccurrences = listOf(RenderedSqlSlotOccurrence(name, key, 0))
            )
        )
        val original = prepared("owner", 11)
        val combined = original.detachedCopy()
        val child = prepared("tenant", 22)
        val imported = combined.importSlots(child).getValue(key)
        child.clear()
        assertEquals(setOf("owner"), original.preparedParameterNames())
        assertEquals(setOf("owner", "tenant"), combined.preparedParameterNames())
        assertEquals(11, combined.binding(key, 0).value)
        assertEquals(22, combined.binding(imported, 0).value)
    }

    private enum class Marker { LEFT, RIGHT }

    /**
     * Build the right UNION branch first and register HAVING before ON. Rendering must
     * follow the resulting SQL, including a named parameter after an opaque fragment.
     * The second render consumes the converted values without invoking the Codec again.
     */
    @Test
    fun unionJoinAndHavingPreserveOccurrenceValuesAndTypes() {
        val slot = SqlParameter.SlotRef("join_and_union", 0)
        val leaf = SqlExpr.Parameter(slot)
        val projection = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(leaf)))
        fun source(value: Any?) = SqlSlotBindings().apply { bind(slot, SqlSlotBinding(value, null)) }
        val plan = SqlSlotBindings()
        val right = plan.importQuery(projection, source(Marker.RIGHT))
        val having = plan.importExpression(leaf, source(4L))
        val where = plan.importExpression(leaf, source(null))
        val on = plan.importExpression(leaf, source(2))
        val left = (plan.importQuery(projection, source(Marker.LEFT)) as SqlQuery.Select).copy(
            from = listOf(SqlTable.Join(
                SqlTable.Ident("parents"), SqlJoinType.Inner, SqlTable.Ident("children"), SqlJoinCondition.On(on)
            )),
            where = where,
            having = having
        )
        val statement = SqlQuery.Set(left, SqlSetOperator.Union(), right,
            orderBy = listOf(SqlOrderingItem(SqlExpr.UnsafeRaw("COALESCE(':literal', /* :comment */ :ordinary)"))))
        val wrapper = SampleMysqlJdbcWrapper()
        var conversions = 0
        val codec = Kronos.registerValueCodec(valueCodec(
            supports = { value, context -> value is Marker && context.direction == ValueCodecDirection.ENCODE },
            convert = { value, _ ->
                conversions++
                (value as Marker).name
            }
        ))
        try {
            val rendered = statement.renderForCore(wrapper, mapOf("ordinary" to 6), slotBindings = plan)
            val rerender = statement.renderPreparedForCore(wrapper, rendered.parameters, plan.preparedFor(rendered))
            assertEquals(rendered.sql, rerender.sql)
            for (result in listOf(rendered, rerender)) {
                val parsed = NamedParameterUtils.parseSqlStatement(result.sql, result.parameters)
                assertTrue(" ON ?" in parsed.jdbcSql && " WHERE ?" in parsed.jdbcSql)
                assertTrue(" HAVING ?" in parsed.jdbcSql && " UNION " in parsed.jdbcSql)
                assertTrue("COALESCE(':literal', /* :comment */ ?)" in parsed.jdbcSql)
                assertEquals(listOf<Any?>("LEFT", 2, null, 4L, "RIGHT", 6), parsed.jdbcParamList.toList())
            }
            assertEquals(2, conversions)
            assertSame(leaf, (projection.select.single() as SqlSelectItem.Expr).expr)
        } finally {
            codec.close()
        }
    }

    /** Expand the same membership tree across widths, consuming each source once. */
    @Test
    fun mixedRawAndExpandingSlotRetainJdbcOrder() {
        val key = SqlParameter.SlotRef("mixed_list", 0)
        val member = SqlExpr.Parameter(key, expandAsList = true)
        val query = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw("COALESCE(:first, ':hidden')"))),
            where = SqlExpr.In(SqlExpr.Column(columnName = "id"), SqlInRightOperand.Values(listOf(member)))
        )
        for (width in listOf(100, 2, 100)) {
            var reads = 0
            val values = Iterable {
                check(++reads == 1)
                (1..width).iterator()
            }
            val bindings = SqlSlotBindings().apply { bind(key, SqlSlotBinding(values, null)) }
            val db = SampleMysqlJdbcWrapper()
            val result = query.renderForCore(db, mapOf("first" to 0), slotBindings = bindings)
            val second = query.renderPreparedForCore(db, result.parameters, bindings.preparedFor(result))
            for (row in listOf(result, second)) {
                val parsed = NamedParameterUtils.parseSqlStatement(row.sql, row.parameters, row.listParameterOccurrences)
                assertEquals(setOf(1), row.listParameterOccurrences)
                assertEquals(width + 1, parsed.jdbcSql.count { it == '?' })
                assertEquals<List<Any?>>((0..width).toList(), parsed.jdbcParamList.toList())
            }
            assertEquals(1, reads)
        }
    }

    /**
     * Keep dialect literals opaque on both the syntax and JDBC passes. A public SQL edit
     * must invalidate the old offsets even when the task still owns its original map.
     */
    @Test
    fun rawDialectQuotesCannotStealTheFollowingSlot() {
        val key = SqlParameter.SlotRef("dialect_bound", 0)
        val fragments = listOf(
            DBType.Postgres to "a[1:2] || a[2:] || \$tag\$:hidden ?\$tag\$",
            DBType.Postgres to "E'it\\'s :hidden ?'",
            DBType.Mssql to "[quoted:field]]name]",
            DBType.Mysql to "'it\\'s :hidden ?' # :line ?\n"
        )
        for ((type, fragment) in fragments) {
            val wrapper = object : SampleMysqlJdbcWrapper() {
                override val dbType: DBType get() = type
            }
            val query = SqlQuery.Select(select = listOf(
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw("COALESCE($fragment, :id)")),
                SqlSelectItem.Expr(SqlExpr.Parameter(key))
            ))
            val slots = SqlSlotBindings().apply { bind(key, SqlSlotBinding(12L, null)) }
            val rendered = query.renderForCore(wrapper, mapOf("id" to 4), slotBindings = slots)
            val parsed = NamedParameterUtils.parseSqlStatement(rendered.sql, rendered.parameters)
            assertEquals("SELECT COALESCE($fragment, ?), ?", parsed.jdbcSql)
            assertEquals(listOf<Any?>(4, 12L), parsed.jdbcParamList.toList())
            val edited = NamedParameterUtils.parseSqlStatement("SELECT :id", rendered.parameters)
            assertEquals("SELECT ?", edited.jdbcSql)
            assertEquals(listOf<Any?>(4), edited.jdbcParamList.toList())
        }
    }

    /** Dialect-free calls preserve SQL arrays, nested parameter paths, casts and legacy numeric keys. */
    @Test
    fun opaqueSqlDoesNotSuppressOrdinaryParameterSyntax() {
        val parsed = NamedParameterUtils.parseSqlStatement(
            "SELECT a[1:2], a[2:], ARRAY[:id], [quoted:field], \$\$:hidden\$\$, :rows[0].id, :0::int"
        )
        assertEquals("SELECT a[1:2], a[2:], ARRAY[?], [quoted:field], \$\$:hidden\$\$, ?, ?::int", parsed.jdbcSql)
        assertEquals<List<String>>(listOf("id", "rows[0].id", "0"), parsed.parameterNames)
    }
}
