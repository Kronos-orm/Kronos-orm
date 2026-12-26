/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.beans.dsl.SqlSlotBinding
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.compiledProjectColumn
import com.kotlinorm.functions.compiledProjectFunction
import com.kotlinorm.functions.KronosFunctionExpressions
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.compiledProjectNullaryFunction
import com.kotlinorm.functions.compiledSortColumn
import com.kotlinorm.orm.join.SourceIdentityCustomer
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.pagination.toCursor
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.testutils.MysqlTestBase
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class SelectSyntaxReuseTest : MysqlTestBase() {
    /**
     * Four independent callers may share a frozen keyset query. Each keeps its own
     * cursor value even after another caller has rebound the same compiler slot.
     */
    @Test
    fun concurrentKeysetPlansKeepExecutionLocalBindings() {
        val slot = SqlParameter.SlotRef("concurrentPage", 0)
        val table = physicalTable(null, "page_workers", null)
        val column = SqlExpr.Column(columnName = "id")
        val order = listOf(orderingItem(column, SqlOrdering.Asc))
        val items = listOf(projectedColumn("id", null), projectedColumn("name", null))
        val condition = SqlExpr.Binary(column, SqlBinaryOperator.GreaterThan, SqlExpr.Parameter(slot))
        val limit = pageLimit(8)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val results = List(4) { worker ->
                workers.submit<Int> {
                    val scope = SqlSlotBindings()
                    scope.bind(slot, SqlSlotBinding(worker, null))
                    val query = SelectQueryCache.assemble(
                        true, null, items, table, condition, null, null, order, limit, null
                    )
                    val copy = scope.detachedCopy()
                    scope.replace(slot, SqlSlotBinding(-1, null))
                    val parameter = (query.where as SqlExpr.Binary).right as SqlExpr.Parameter
                    copy.binding(parameter.parameter as SqlParameter.SlotRef, 0).value as Int
                }
            }
            assertEquals(listOf(0, 1, 2, 3), results.map { it.get(10, TimeUnit.SECONDS) })
        } finally {
            workers.shutdownNow()
        }
    }

    /**
     * A callback may retain public mutable maps. Planning must snapshot their contents
     * after a late named binding, then keep the old values when the page is reused.
     */
    @Test
    fun namedMapsRemainStableAcrossEmptyAndPopulatedCopies() {
        val query = SubqueryUser().select()
        val context = query.context
        val predicate = KTableForCondition<SubqueryUser>(context.sourceBinding)
        val id = context.allColumns.first { it.name == "id" }
        val source = predicate.sourceValues
        source["id"] = 13
        assertSame(source, predicate.sourceValues)
        val expr = predicate.bindParameter(id, source["id"], "lower")
        context.andWhere(expr, predicate.capturedValues, predicate.capturedFields)
        predicate.parameterValues.clear()
        predicate.parameterFields.clear()
        val page = SubqueryUser().select()
        val values = page.context.parameterValues
        val fields = page.context.parameterFields
        page.context.copyStateFrom(context)
        assertEquals(13, values["lower"])
        assertSame(id, fields["lower"])
        val plan = page.toSqlQueryPlan()
        page.context.copyStateFrom(SubqueryUser().select().context)
        assertSame(values, page.context.parameterValues)
        assertSame(fields, page.context.parameterFields)
        assertEquals(emptyMap(), values)
        assertEquals(emptyMap(), fields)
        assertEquals(13, plan.parameters["lower"])
        assertSame(id, plan.parameterFields["lower"])
    }

    /**
     * Two physical columns use the direct positions. A third expression must retain
     * encounter order after close, even when its label came from a computed aggregate.
     */
    @Test
    fun physicalPairAndAggregateRetainProjectionOrder() {
        val source = SubqueryUser()
        val scope = KTableForSelect<SubqueryUser>(source.select().context.sourceBinding)
        scope.physicalSelection = PhysicalSelection()
        compiledProjectColumn(scope, source, "id", "", "pairId", 1L)
        compiledProjectColumn(scope, source, "name", "", "pairName", 2L)
        val selection = requireNotNull(scope.physicalSelection)
        assertEquals(listOf("id", "name"), selection.items.map { it.metadata?.outputName })
        compiledProjectNullaryFunction(scope, "count", "total", "pairCount")
        assertSame(selection, scope.physicalSelection)
        selection.close()
        assertEquals(listOf("id", "name", "total"), selection.items.map { it.metadata?.outputName })
        assertEquals(listOf("id", "name"), selection.fields.keys.toList())
        assertEquals(3, selection.records().size)
    }

    /** The sort receiver must keep the exposed list live after promotion and clearing. */
    @Test
    fun singleSortKeySurvivesExposingAndEditingTheList() {
        val source = SubqueryUser()
        val sort = KTableForSort<SubqueryUser>(source.select().context.sourceBinding, SqlOrdering.Desc)
        compiledSortColumn(sort, source, "id", "", "firstOrder", 1L)
        val first = requireNotNull(sort.singleSortItem)
        assertEquals(SqlOrdering.Desc, first.ordering)
        val visible = sort.sortedItems
        assertSame(first, visible.single())
        assertEquals(null, sort.singleSortItem)
        visible.clear()
        compiledSortColumn(sort, source, "name", "asc", "secondOrder", 2L)
        assertSame(visible, sort.sortedItems)
        assertEquals(SqlOrdering.Asc, visible.single().ordering)
        assertEquals("name", (visible.single() as KTableForSort.SortItem.FieldItem).field.name)
    }

    /** A later physical column promotes the compact pair without losing aliases or field identity. */
    @Test
    fun compactFieldsPromoteInOrderAndKeepSnapshots() {
        val source = SubqueryUser()
        val scope = KTableForSelect<SubqueryUser>(source.select().context.sourceBinding)
        val selection = PhysicalSelection()
        scope.physicalSelection = selection
        compiledProjectColumn(scope, source, "id", "key", "firstId", 1L)
        compiledProjectColumn(scope, source, "name", "alias", "secondName", 2L)
        val pair = selection.fields
        // Both the original SQL name and its independent output alias must survive.
        assertEquals(true, selection.matchesFields())
        val renamed = pair.getValue("alias")
        val original = renamed.columnName
        renamed.columnName = "new_column"
        assertEquals(false, selection.matchesFields())
        renamed.columnName = original
        assertEquals(true, selection.matchesFields())
        val selected = selection.selectedFields()
        assertEquals(listOf("key", "alias"), selected.map { it.name })
        assertEquals(true, selection.matchesFields(selected))
        compiledProjectColumn(scope, source, "id", "other", "thirdId", 3L)
        assertEquals(listOf("key", "alias", "other"), selection.fields.keys.toList())
        assertEquals(listOf("key", "alias"), pair.keys.toList())
        assertSame(pair["alias"], selection.fields["alias"])
        assertEquals(false, selection.matchesFields(selected))
        assertEquals(true, selection.matchesFields(selection.selectedFields()))
    }

    /** The cached intermediate offset must remain independent of the following row bound. */
    @Test
    fun offsetOnlyDoesNotCaptureFollowingLimit() {
        val initial: SqlLimit? = null
        val offset = initial.skipping(50)
        assertSame(offset, initial.skipping(50))
        assertEquals(null, offset.fetch)
        assertEquals(pageLimit(100, 50), offset.taking(100))
        assertEquals(pageLimit(20, 50), offset.taking(20))
        assertEquals(pageLimit(20, 51), offset.skipping(1).taking(20))
        assertNotEquals(initial.taking(20), initial.skipping(0).taking(20))
    }

    /**
     * First page, forward seek, reverse seek and exact lookup share one projection.
     * Different comparison shapes should coexist, yet still compare all bound names.
     */
    @Test
    fun alternatingPagesDoNotEvictEachOtherOrMixParameterNames() {
        val id = SqlExpr.Column(columnName = "id")
        val table = physicalTable(null, "page_rows", null)
        val fields = listOf(projectedColumn("id", null), projectedColumn("name", null))
        val order = listOf(orderingItem(id, SqlOrdering.Asc))
        fun page(operator: SqlBinaryOperator?, name: String = "bound"): SqlQuery.Select {
            val predicate = operator?.let { SqlExpr.Binary(id, it, SqlExpr.Parameter(SqlParameter.Named(name))) }
            return SelectQueryCache.assemble(true, null, fields, table, predicate, null, null, order, pageLimit(8), null)
        }
        val variants = listOf(null, SqlBinaryOperator.GreaterThan, SqlBinaryOperator.LessThan, SqlBinaryOperator.Equal)
        val pages = variants.map { page(it) }
        variants.forEachIndexed { i, operator -> assertSame(pages[i], page(operator)) }
        assertNotEquals(pages[1], page(SqlBinaryOperator.GreaterThan, "nextBound"))
    }

    /** Before planning, a FIR column should already own its final expression and output alias. */
    @Test
    fun firColumnHasFinalMetadataAtCapture() {
        val query = SubqueryUser().select { [it.id.alias("accountId")] }
        val captured = requireNotNull(query.context.physicalSelection)
        val item = captured.items.single()
        assertSame(requireNotNull(item.metadata).expression, item.expr)
        assertSame(captured.fields, query.context.selectedFieldsByOutputName)
        assertEquals("accountId", item.alias)
        assertEquals(item, (query.toSqlQuery() as SqlQuery.Select).select.single())
    }

    /** The cached SQL item must not retain the aliased Field from another callback. */
    @Test
    fun aliasedFieldMetadataBelongsToEachSelection() {
        fun capture(): PhysicalSelection {
            val source = SubqueryUser()
            val scope = KTableForSelect<SubqueryUser>(source.select().context.sourceBinding)
            scope.physicalSelection = PhysicalSelection()
            compiledProjectColumn(scope, source, "id", "accountId", "fieldOwner", 2L)
            return requireNotNull(scope.physicalSelection)
        }
        val first = capture()
        val second = capture()
        assertSame(first.items.single(), second.items.single())
        assertNotSame(first.fields.getValue("accountId"), second.fields.getValue("accountId"))
        first.fields.getValue("accountId").name = "changed"
        assertEquals(false, first.matchesFields())
        assertEquals(true, second.matchesFields())
        assertEquals("accountId", second.items.single().metadata?.outputName)
    }

    /** A dynamic callback can retain and mutate both public lists independently of the snapshot. */
    @Test
    fun exposedListsTrackAppendsAndReserveLaterAliases() {
        val source = SubqueryUser()
        val context = source.select().context
        val callback = KTableForSelect<SubqueryUser>(context.sourceBinding)
        callback.physicalSelection = PhysicalSelection()
        compiledProjectColumn(callback, source, "id", "rowId", "first", 1L)
        compiledProjectNullaryFunction(callback, "count", "rowId", "countRows")
        assertEquals(null, callback.fieldOverrides)
        val fields = callback.fields
        val items = callback.selectItems
        compiledProjectColumn(callback, source, "name", "rowId_1", "next", 2L)
        callback.addRawSql("1", "constant")
        assertEquals(2, fields.size)
        assertEquals(2, items.size)
        context.setProjectionItems(callback.projectionItems, callback.fieldOverrides)
        fields.clear()
        items.clear()
        callback.projectionItems.clear()
        assertEquals(setOf("rowId", "rowId_1"), context.selectedFieldsByOutputName.keys)
        val count = context.projectionItems[1] as KTableForSelect.ProjectionItem.SelectItemValue
        assertEquals("rowId_2", (count.item as com.kotlinorm.syntax.statement.SqlSelectItem.Expr).alias)
    }

    /** A retained receiver can keep collecting fields without editing previously published SQL. */
    @Test
    fun publishedProjectionSurvivesLaterCallbackAppends() {
        val source = SubqueryUser()
        val context = source.select().context
        val callback = KTableForSelect<SubqueryUser>(context.sourceBinding)
        callback.physicalSelection = PhysicalSelection()
        compiledProjectColumn(callback, source, "id", "", "first", 1L)
        val captured = requireNotNull(callback.physicalSelection)
        context.adoptPhysicalSelection(captured)
        compiledProjectColumn(callback, source, "name", "", "next", 2L)
        assertEquals(2, callback.fields.size)
        assertEquals(setOf("id"), context.selectedFieldsByOutputName.keys)
        assertEquals(1, captured.items.size)
    }

    /** A page and its count snapshot share the grouped output, including aggregate metadata. */
    @Test
    fun groupedColumnsSurvivePaginationCopy() {
        val source = SubqueryUser().select()
        val callback = KTableForSelect<SubqueryUser>(source.context.sourceBinding)
        callback.physicalSelection = PhysicalSelection()
        val row = SubqueryUser()
        compiledProjectColumn(callback, row, "id", "", "id", 1L)
        compiledProjectNullaryFunction(callback, "count", "total", "groupCount")
        val selection = requireNotNull(callback.physicalSelection)
        source.context.adoptPhysicalSelection(selection)
        source.groupBy { it.id }.take(5)
        val page = SubqueryUser().select()
        page.context.copyStateFrom(source.context)
        assertSame(selection.items, requireNotNull(page.context.physicalSelection).items)
        val query = page.toSqlQuery() as SqlQuery.Select
        assertEquals(listOf("id", "total"), query.select.map {
            (it as com.kotlinorm.syntax.statement.SqlSelectItem.Expr).metadata?.outputName
        })
        assertEquals(1, query.groupBy?.items?.size)
    }

    /** The same SQL function with another output name must not inherit an earlier label. */
    @Test
    fun countProjectionIncludesTheRequestedAliasInItsKey() {
        val first = KTableForSelect<SubqueryUser>()
        val second = KTableForSelect<SubqueryUser>()
        compiledProjectNullaryFunction(first, "count", "total", "countRows")
        compiledProjectNullaryFunction(second, "count", "total", "countRows")
        assertSame(first.selectItems.single(), second.selectItems.single())
        compiledProjectNullaryFunction(second, "count", "other", "countRows")
        assertNotEquals(first.selectItems.single(), second.selectItems.last())
    }

    /** Exercise the FIR path itself, before FROM planning can evict a projection entry. */
    @Test
    fun firCountProjectionSharesItsSelectItem() {
        fun create() = requireNotNull(SubqueryUser().select { count().alias("rowCount") }
            .context.physicalSelection)
        val first = create()
        val second = create()
        assertSame(first.items.single(), second.items.single())
        assertEquals(emptyMap(), first.fields)
    }

    /** A shared call site must keep both the requested alias and the current column. */
    @Test
    fun unaryProjectionPreservesAliasesAndColumnsAcrossCalls() {
        fun project(field: String, label: String): com.kotlinorm.syntax.statement.SqlSelectItem.Expr {
            val source = SubqueryUser()
            val scope = KTableForSelect<SubqueryUser>(source.select().context.sourceBinding)
            scope.physicalSelection = PhysicalSelection()
            compiledProjectFunction(scope, source, field, "count", label, "countOne", 6L)
            return requireNotNull(scope.physicalSelection).items.single()
        }
        val first = project("name", "total")
        val second = project("id", "total")
        val renamed = project("id", "alternative")
        assertNotEquals(first.expr, second.expr)
        assertEquals(second.expr, renamed.expr)
        assertEquals("total", second.alias)
        assertEquals("alternative", renamed.alias)
        assertEquals(renamed.expr, renamed.metadata?.expression)
    }

    /** Two rows of the same type execute the same helper call but must keep different qualifiers. */
    @Test
    fun cachedColumnsFollowSelfJoinAliases() {
        val left = SourceIdentityCustomer()
        val right = SourceIdentityCustomer()
        val frame = SourceIdentityScope.frame(listOf(left, right))
        SourceIdentityScope.withFrame(frame) {
            val selection = KTableForSelect<SourceIdentityCustomer>()
            val sorting = KTableForSort<SourceIdentityCustomer>()
            for (source in listOf(left, right)) {
                compiledProjectColumn(selection, source, "id", "", "selfProject", 2L)
                compiledSortColumn(sorting, source, "id", "desc", "selfOrder", 3L)
            }
            val expected = listOf(frame.aliasForSource(left), frame.aliasForSource(right))
            assertNotEquals(expected.first(), expected.last())
            assertEquals(expected, selection.projectionItems.map {
                (it as KTableForSelect.ProjectionItem.FieldItem).expr?.tableName
            })
            assertEquals(expected, sorting.sortedItems.map {
                (it as KTableForSort.SortItem.FieldItem).expr?.tableName
            })
        }
    }

    /** One call site can be reused in both physical and join scopes without leaking qualifiers. */
    @Test
    fun functionColumnsFollowCurrentScope() {
        val left = SourceIdentityCustomer()
        val right = SourceIdentityCustomer()
        val selection = KTableForSelect<SourceIdentityCustomer>()
        fun argument(): SqlExpr.Column {
            val field = compiledColumn(right, "name")
            val fn = selection.compiledUnaryFunction(field, "lower", "nameLower", 6L) as SqlExpr.Function
            return fn.args.single() as SqlExpr.Column
        }
        assertEquals(null, argument().tableName)
        val frame = SourceIdentityScope.frame(listOf(left, right))
        SourceIdentityScope.withFrame(frame) {
            val joined = KronosFunctionExpressions.withQualifiedFieldArgs { argument() }
            assertEquals(frame.aliasForSource(right), joined.tableName)
        }
        assertEquals(null, argument().tableName)
    }

    /** Check real clause assembly, including repeated fresh queries that share no mutable builder. */
    @Test
    fun freshQueriesShareOnlyValueFreeSyntax() {
        fun plan() = SubqueryUser().select { [it.id] }.groupBy { [it.id] }
            .orderBy { it.id }.skip(12).take(5).toSqlQuery() as SqlQuery.Select
        val first = plan()
        val second = plan()
        // Entries can be evicted between clauses. Test structural equivalence of the
        // complete plans and direct identity reuse without intervening cache traffic.
        assertEquals(first, second)
        assertSame(physicalTable(null, "t", null), physicalTable(null, "t", null))
        val id = SqlExpr.Column(columnName = "id")
        assertSame(singleGroup(id), singleGroup(id))
        assertSame(orderingItem(id, SqlOrdering.Asc), orderingItem(id, SqlOrdering.Asc))
        assertSame(pageLimit(5, 12), pageLimit(5, 12))
        assertEquals(SqlLimit.limit(5, 12), second.limit)
        assertNotEquals(pageLimit(5, 0), pageLimit(5))
        assertNotEquals(pageLimit(5, 12), pageLimit(12, 5))
    }

    /** Explicit qualified names must never collapse a database and table into one dotted part. */
    @Test
    fun qualifiedColumnPreservesIdentifierBoundaries() {
        val expr = SqlExpr.Column("db.users", "id", SqlIdentifier.of("db", "users"))
        val grouping = singleGroup(expr).items.single() as SqlGroupingItem.Expr
        assertSame(expr, grouping.item)
        assertSame(expr, orderingItem(expr, SqlOrdering.Desc).expr)
        assertNotEquals(physicalTable(null, "db.users", null), physicalTable("db", "users", null))
    }

    /** The second render has a new ordering direction and an ordinary binding using the cursor's base name. */
    @Test
    fun changedOrderAndOverlappingBindingsInvalidateCursorPredicate() {
        val query = SubqueryUser().select().orderBy { it.id }
        query.context.cursorSpec = CursorSpec(mapOf("id" to 1).toCursor(), 10)
        val first = query.toSqlQueryPlan()
        query.orderByDesc { it.id }
        query.context.parameterValues["cursor_id"] = 99
        query.context.cursorSpec = CursorSpec(mapOf("id" to 2).toCursor(), 10)
        val second = query.toSqlQueryPlan()
        val before = (first.query as SqlQuery.Select).where as SqlExpr.Binary
        val after = (second.query as SqlQuery.Select).where as SqlExpr.Binary
        assertEquals(SqlBinaryOperator.GreaterThan, before.operator)
        assertEquals(SqlBinaryOperator.LessThan, after.operator)
        assertEquals(SqlParameter.Named("cursor_id@1"), (after.right as SqlExpr.Parameter).parameter)
        assertEquals(99, second.parameters["cursor_id"])
        assertEquals(2, second.parameters["cursor_id@1"])
        assertEquals(1, first.parameters["cursor_id"])
    }
}
