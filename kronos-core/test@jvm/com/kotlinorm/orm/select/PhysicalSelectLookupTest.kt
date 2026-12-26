/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.orm.select

import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.beans.config.KronosCommonStrategy
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForCondition
import com.kotlinorm.beans.dsl.PhysicalSelection
import com.kotlinorm.database.snapshotColumn
import com.kotlinorm.database.snapshotReference
import com.kotlinorm.enums.DBType
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.pagination.CursorSpec
import com.kotlinorm.orm.pagination.toCursor
import com.kotlinorm.orm.sql.CompiledSqlAstCache
import com.kotlinorm.orm.sql.SmallBindings
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlNullsOrdering
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlLock
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.wrappers.SampleMysqlJdbcWrapper
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Exercise the early probe independently of the planner's ordinary assembly on a miss. */
class PhysicalSelectLookupTest : MysqlTestBase() {
    private val id = SqlExpr.Column(columnName = "id")
    private val name = SqlExpr.Column(columnName = "name")
    private val columns = listOf(projectedColumn("id", null), projectedColumn("name", null))
    private val order = SqlOrderingItem(id, SqlOrdering.Asc)
    private val limit = pageLimit(9, 3)

    /** Publish through the normal admission rules so the lookup never sees an unverified AST. */
    private fun assemble(
        source: SqlTable = physicalTable(null, "lookup_rows", null),
        projection: List<SqlSelectItem> = columns,
        where: SqlExpr? = null,
        ordering: SqlOrderingItem = order
    ) = SelectQueryCache.assemble(
        true, null, projection, source, where, singleGroup(id), null, listOf(ordering), limit, null
    )

    /**
     * Reuse all immutable leaves, then vary one clause at a time. An outer list
     * can be edited after publication. Its contents, including the last alias,
     * must still match the frozen query before the planner skips assembly.
     */
    @Test
    fun compiledLeavesStillRequireTheCompleteShape() {
        val key = snapshotColumn(null, "id")
        val marker = SqlExpr.Parameter(SqlParameter.SlotRef("recentSelect", 0))
        val predicate = SqlExpr.Binary(key, SqlBinaryOperator.Equal, marker)
        val source = physicalTable(null, "recent_rows", null)
        val projection = (columns + projectedColumn("id", "otherId")).toMutableList()
        val query = assemble(source, projection, predicate, SqlOrderingItem(key, SqlOrdering.Asc))
        val group = requireNotNull(query.groupBy).items.single() as SqlGroupingItem.Expr
        fun find(
            table: String = source.name,
            grouping: SqlExpr = group.item,
            direction: SqlOrdering = SqlOrdering.Asc,
            filter: SqlExpr = predicate
        ) = SelectQueryCache.findPhysical(table, projection, filter, grouping, key, direction, null, limit)

        assertSame(query, find())
        assertSame(query, find(filter = predicate.copy()))
        assertNull(find(table = "other_rows"))
        assertNull(find(grouping = name))
        assertNull(find(direction = SqlOrdering.Desc))
        assertNull(find(filter = predicate.copy(operator = SqlBinaryOperator.NotEqual)))
        val last = projection.removeAt(projection.lastIndex)
        assertNull(find())
        projection.add(projectedColumn("id", "newId"))
        assertNull(find())
        projection[projection.lastIndex] = last
        assertSame(query, find())
    }

    /** GROUP BY DISTINCT must not be treated as the plain grouping already in the cache. */
    @Test
    fun quantifiedGroupingKeepsItsModifierAfterAnOrdinaryHit() {
        val clause = ReuseParent().select { it.id }
        val group = singleGroup(snapshotColumn(null, "id"))
        clause.context.grouping = group
        val plain = clause.toSqlQueryPlan().query as SqlQuery.Select
        assertEquals(group, plain.groupBy)
        clause.context.grouping = group.copy(quantifier = SqlQuantifier.Distinct)
        val distinct = clause.toSqlQueryPlan().query as SqlQuery.Select
        assertEquals(SqlQuantifier.Distinct, distinct.groupBy?.quantifier)
        assertNull(plain.groupBy?.quantifier)
    }

    /**
     * These table names have the same String hash. Both queries share their
     * predicate, labels and even the first column instance. Concurrent replacement
     * can cause a miss, but no reader may receive the other worker's source or alias.
     */
    @Test
    fun collidingPublicationsNeverReturnAnotherWorkersProjection() {
        val key = snapshotColumn(null, "id")
        val predicate = SqlExpr.Binary(key, SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("id")))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val requests = List(4) { worker ->
                pool.submit {
                    val table = if (worker % 2 == 0) "probe_Aa" else "probe_BB"
                    val source = physicalTable(null, table, null)
                    val projection = listOf(columns.first(), projectedColumn("name", "worker$worker"))
                    repeat(64) {
                        val query = SelectQueryCache.findPhysical(table, projection, predicate, null, null, null, null, null)
                            ?: SelectQueryCache.assemble(
                                true, null, projection, source, predicate, null, null, emptyList(), null, null
                            )
                        assertEquals(source, query.from.single())
                        assertEquals(projection, query.select)
                        assertEquals(predicate, query.where)
                    }
                }
            }
            requests.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Optional inputs can remove the predicate, produce an IS test, or keep a
     * placeholder bound to JDBC NULL. Each SQL shape owns its physical query.
     */
    @Test
    fun omittedAndExplicitNullTestsStayWarmAlongsideScalarEquality() {
        val absent = assemble()
        val isNull = SqlExpr.Binary(id, SqlBinaryOperator.Is(), SqlExpr.NullLiteral)
        val notNull = isNull.copy(operator = SqlBinaryOperator.Is(withNot = true))
        val bound = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("p")))
        val nullable = assemble(where = isNull)
        val present = assemble(where = notNull)
        val equals = assemble(where = bound)

        // Reconstruct the predicates so these checks exercise structural matching.
        repeat(3) {
            assertSame(absent, assemble())
            assertSame(nullable, assemble(where = isNull.copy()))
            assertSame(present, assemble(where = notNull.copy()))
            assertSame(equals, assemble(where = bound.copy()))
        }
    }

    /** Same bucket, same predicate kind and arity, but every expression must still match. */
    @Test
    fun compareAllResolvedExpressionsAndFlags() {
        val predicate = SqlExpr.Binary(id, SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("p")))
        val query = assemble(where = predicate)
        fun find(
            filter: SqlExpr = predicate,
            group: SqlExpr = id,
            key: SqlExpr = id,
            quantifier: SqlQuantifier? = null
        ) = SelectQueryCache.findPhysical(
            "lookup_rows", columns, filter, group, key, SqlOrdering.Asc, quantifier, limit
        )
        assertSame(query, find())
        assertNull(find(filter = predicate.copy(left = name)))
        assertNull(find(group = name))
        assertNull(find(key = name))
        assertNull(find(quantifier = SqlQuantifier.Distinct))

        // An ordinary ascending key must not reuse an explicit NULLS FIRST clause.
        assemble(where = predicate, ordering = order.copy(nullsOrdering = SqlNullsOrdering.First))
        assertNull(find())
    }

    /** A dotted label, a database qualifier and a table alias can print similar text. */
    @Test
    fun sourceAndProjectionAreCheckedBeyondTheirHashes() {
        fun find(table: String) = SelectQueryCache.findPhysical(
            table, columns, null, id, id, SqlOrdering.Asc, null, limit
        )
        assemble(source = physicalTable("tenant", "rows", null))
        assertNull(find("tenant.rows"))
        assemble(source = physicalTable(null, "lookup_rows", "parent"))
        assertNull(find("lookup_rows"))
        // Equal string hashes and identical first columns are not sufficient.
        assemble(source = physicalTable(null, "Aa", null))
        assertNull(find("BB"))
        assemble(projection = listOf(columns.first(), projectedColumn("name", "renamed")))
        assertNull(find("lookup_rows"))
    }

    /**
     * Two separately compiled ranges with the same projection must keep their own
     * slot references. IN and NOT IN also need independent cache entries even when
     * they expand the same named parameter.
     */
    @Test
    fun alternatingRangeSitesAndMembershipPolarityDoNotEvictEachOther() {
        fun range(site: String) = SqlExpr.Binary(
            SqlExpr.Binary(id, SqlBinaryOperator.GreaterThanEqual, SqlExpr.Parameter(SqlParameter.SlotRef(site, 0))),
            SqlBinaryOperator.And,
            SqlExpr.Binary(id, SqlBinaryOperator.LessThan, SqlExpr.Parameter(SqlParameter.SlotRef(site, 1)))
        )
        val first = assemble(where = range("rangeA"))
        val second = assemble(where = range("rangeB"))
        assertSame(first, assemble(where = range("rangeA")))
        assertSame(second, assemble(where = range("rangeB")))

        val item = SqlExpr.Parameter(SqlParameter.Named("ids"), expandAsList = true)
        val included = SqlExpr.In(id, SqlInRightOperand.Values(listOf(item)))
        val excluded = included.copy(withNot = true)
        val positive = assemble(where = included)
        val negative = assemble(where = excluded)
        assertSame(positive, assemble(where = included.copy()))
        assertSame(negative, assemble(where = excluded.copy()))
    }

    /** Guard against reintroducing deterministic eviction for three alternating scalar projections. */
    @Test
    fun independentScalarShapesAndSlotsCanCoexist() {
        fun read(column: String, site: String): SqlQuery.Select {
            val argument = SqlExpr.Parameter(SqlParameter.SlotRef(site, 0))
            return assemble(
                projection = listOf(projectedColumn(column, null)),
                where = SqlExpr.Binary(id, SqlBinaryOperator.Equal, argument)
            )
        }
        val first = read("a", "lookupA")
        val second = read("b", "lookupA")
        val third = read("a", "lookupB")
        assertSame(first, read("a", "lookupA"))
        assertSame(second, read("b", "lookupA"))
        assertSame(third, read("a", "lookupB"))
    }

    /**
     * Planning snapshots bindings before reading the connector. Verify both cold and hot paths
     * with a stateful getter, then request SQL Server paging against the same builder.
     */
    @Test
    fun dialectCallbackRunsOnceAndCanSupplyAnOrderAfterACacheHit() {
        val clause = ReuseParent().select { [it.id] }.skip(3).take(9)
        val planner = SelectPlanner(clause.context)
        var reads = 0
        var dialect = DBType.Mysql
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override val dbType: DBType
                get() {
                    reads++
                    clause.context.parameterValues["stamp"] = reads
                    return dialect
                }
        }
        clause.context.parameterValues["stamp"] = 0
        val first = planner.plan(wrapper)
        val second = planner.plan(wrapper)
        assertSame(first.query, second.query)
        assertEquals(0, first.parameters["stamp"])
        assertEquals(1, second.parameters["stamp"])
        assertEquals(2, reads)

        dialect = DBType.Mssql
        val paged = planner.plan(wrapper).query as SqlQuery.Select
        assertNotSame(first.query, paged)
        assertEquals(order, paged.orderBy.single())
        assertEquals(3, reads)
    }

    /**
     * A connector can replace the entire order list during planning. Verify
     * that switching from no order to one or more keys never replays that
     * callback or carries old keys into the next plan or a count request.
     */
    @Test
    fun liveOrderChangesAreReadOnceBeforeFiltering() {
        val clause = ReuseParent().select { it.id }
        val planner = SelectPlanner(clause.context)
        val ascending = SelectOrderItem.ExprItem(id, SqlOrdering.Asc)
        val descending = SelectOrderItem.ExprItem(name, SqlOrdering.Desc)
        val shapes = listOf<List<SelectOrderItem.ExprItem>>(
            emptyList(), listOf(ascending), listOf(descending, ascending), emptyList()
        )
        var reads = 0
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override val dbType: DBType
                get() {
                    clause.context.orderByItems = shapes[reads++]
                    return DBType.Mysql
                }
        }
        // A count never requests a SQL Server page order, even between ordinary builds.
        for ((index, shape) in shapes.withIndex()) {
            val query = planner.plan(wrapper).query as SqlQuery.Select
            assertEquals(shape.map { SqlOrderingItem(it.expr, it.ordering) }, query.orderBy)
            val count = planner.planTotalCount(wrapper).query as SqlQuery.Select
            assertEquals(emptyList(), count.orderBy)
            assertEquals(index + 1, reads)
        }
    }

    /** FROM is already captured, but a dialect getter can change how the next predicate binds. */
    @Test
    fun aggregateRetainsTheSourceAndReadsLaterClausesAfterTheDialect() {
        val clause = ReuseParent().select { count().alias("liveTotal") }
        val planner = SelectPlanner(clause.context)
        val original = planner.plan(SampleMysqlJdbcWrapper()).query as SqlQuery.Select
        val column = SqlExpr.Column("reuse_parent", "id")
        val test = SqlExpr.Binary(column, SqlBinaryOperator.Is(), SqlExpr.NullLiteral)
        var reads = 0
        val wrapper = object : SampleMysqlJdbcWrapper() {
            override val dbType: DBType
                get() {
                    reads++
                    clause.context.sourceTableAlias = "p"
                    clause.context.databaseName = "next_db"
                    clause.context.where = test
                    clause.context.distinct = true
                    clause.context.limit = limit
                    return DBType.Mysql
                }
        }
        val changed = planner.plan(wrapper).query
        assertEquals(1, reads)
        assertEquals(
            original.copy(
                quantifier = SqlQuantifier.Distinct,
                where = test.copy(left = SqlExpr.Column("p", "id")),
                limit = limit
            ),
            changed
        )
    }

    /** A filter getter can add grouping and a lock after the order and distinct flag were captured. */
    @Test
    fun unorderedProjectionKeepsFilterEditsWithoutReplayingTheGetter() {
        val clause = ReuseParent().select { [it.id] }
        val planner = SelectPlanner(clause.context)
        val wrapper = SampleMysqlJdbcWrapper()
        val original = planner.plan(wrapper).query as SqlQuery.Select
        val group = singleGroup(id)
        val having = SqlExpr.Binary(id, SqlBinaryOperator.GreaterThan, SqlExpr.NumberLiteral("0"))
        var reads = 0
        val deleted = object : Field("deleted", "deleted") {
            override var columnName: String
                get() {
                    reads++
                    clause.context.orderByItems = listOf(SelectOrderItem.ExprItem(id, SqlOrdering.Desc))
                    clause.context.distinct = true
                    clause.context.grouping = group
                    clause.context.having = having
                    clause.context.limit = limit
                    clause.context.lock = SqlLock.Share()
                    return super.columnName
                }
                set(value) { super.columnName = value }
        }
        clause.context.logicDeleteStrategy = KronosCommonStrategy(true, deleted)
        val changed = planner.plan(wrapper).query
        assertEquals(1, reads)
        assertEquals(
            original.copy(
                where = SqlExpr.Binary(
                    SqlExpr.Column(columnName = "deleted"), SqlBinaryOperator.Equal, SqlExpr.NumberLiteral("0")
                ),
                groupBy = group, having = having, limit = limit, lock = SqlLock.Share()
            ),
            changed
        )
    }

    /** A reused keyset query has a stable comparison but each cursor gets its own value. */
    @Test
    fun cursorValuesAreReboundBeforeReturningACachedStatement() {
        val clause = ReuseParent().select { [it.id] }.orderBy { it.id }.take(8)
        val planner = SelectPlanner(clause.context)
        val wrapper = SampleMysqlJdbcWrapper()
        fun plan(after: Int): SqlQueryPlan {
            clause.context.cursorSpec = CursorSpec(mapOf("id" to after).toCursor(), 8)
            return planner.plan(wrapper)
        }
        val first = plan(24)
        val second = plan(32)
        assertSame(first.query, second.query)
        assertEquals(24, first.parameters["cursor_id"])
        assertEquals(32, second.parameters["cursor_id"])
    }

    /**
     * A strategy field can have a live getter. Changing caller-owned ORDER BY syntax in that
     * getter must not retroactively rename a key already resolved before the WHERE clause.
     */
    @Test
    fun snapshotSimpleOrderNamesBeforeApplyingStrategy() {
        val clause = ReuseParent().select { [it.id] }
        val parts = mutableListOf("id")
        val key = SqlExpr.Column(columnName = "id", identifier = SqlIdentifier(parts))
        clause.context.orderByItems = listOf(SelectOrderItem.ExprItem(key, SqlOrdering.Asc))
        val deleted = object : Field("deleted", "deleted") {
            override var columnName: String
                get() {
                    parts[0] = "changed"
                    return super.columnName
                }
                set(value) { super.columnName = value }
        }
        clause.context.logicDeleteStrategy = KronosCommonStrategy(true, deleted)
        val query = SelectPlanner(clause.context).plan(SampleMysqlJdbcWrapper()).query as SqlQuery.Select
        assertEquals("changed", parts.single())
        assertEquals(order, query.orderBy.single())
    }

    /** Direct parameters retain their field and initial value even if the callback escapes. */
    @Test
    fun aPatchedLookupNeverChangesTheEarlierSnapshot() {
        val clause = ReuseParent().select()
        val context = clause.context
        val field = context.allColumns.first { it.name == "id" }
        val filter = KTableForCondition<ReuseParent>(context.sourceBinding)
        val argument = filter.bindParameter(field, 13, "lookup")
        filter.addCondition(SqlExpr.Binary(id, SqlBinaryOperator.Equal, argument))
        context.capturePredicate(filter, forHaving = false)
        val before = clause.toSqlQueryPlan()
        assertIs<SmallBindings<*>>(before.parameters)
        assertSame(context.capturedValues, before.parameters)
        assertSame(field, before.parameterFields["lookup"])

        // Neither later callback edits nor an explicit patch should mutate a published plan.
        filter.parameterValues["lookup"] = 41
        filter.parameterFields.clear()
        assertEquals(13, clause.toSqlQueryPlan().parameters["lookup"])
        clause.patch("lookup" to 27)
        assertEquals(27, clause.toSqlQueryPlan().parameters["lookup"])
        assertEquals(13, before.parameters["lookup"])
        assertSame(field, before.parameterFields["lookup"])
    }

    /**
     * A second parameter whose value is null is still a real SQL occurrence. A page can
     * share the initial frozen pair, then promote its own maps without affecting the source.
     */
    @Test
    fun nullablePairAndPageEditsKeepIndependentBindings() {
        val clause = ReuseParent().select()
        val context = clause.context
        val field = context.allColumns.first { it.name == "id" }
        val filter = KTableForCondition<ReuseParent>(context.sourceBinding)
        val lower = filter.bindParameter(field, 5, "from")
        val upper = filter.bindParameter(field, null, "until")
        filter.addCondition(SqlExpr.Between(id, lower, upper))
        context.capturePredicate(filter, forHaving = false)
        val original = clause.toSqlQueryPlan()
        assertIs<SmallBindings<*>>(original.parameters)
        assertEquals(mapOf<String, Any?>("from" to 5, "until" to null), original.parameters)

        val page = ReuseParent().select()
        page.context.copyStateFrom(context)
        page.context.parameterValues["until"] = 17
        page.context.parameterFields.clear()
        val copy = page.toSqlQueryPlan()
        assertEquals(17, copy.parameters["until"])
        assertEquals(emptyMap(), copy.parameterFields)
        assertNull(original.parameters["until"])
        assertSame(field, original.parameterFields["until"])
        assertSame(original.parameters, clause.toSqlQueryPlan().parameters)
    }

    /** The same name in HAVING must be renamed after WHERE, including an explicit suffix. */
    @Test
    fun laterPredicatesUseTheOriginalSuffixAllocator() {
        val clause = ReuseParent().select()
        val context = clause.context
        val field = context.allColumns.first { it.name == "id" }
        fun add(key: String, value: Int, having: Boolean) {
            val filter = KTableForCondition<ReuseParent>(context.sourceBinding)
            val parameter = filter.bindParameter(field, value, key)
            filter.addCondition(SqlExpr.Binary(id, SqlBinaryOperator.Equal, parameter))
            context.capturePredicate(filter, having)
        }
        add("key", 11, false)
        add("key@5", 22, false)
        add("key", 33, true)
        assertEquals(mapOf<String, Any?>("key" to 11, "key@5" to 22, "key@6" to 33), context.capturedValues)
        val having = context.having as SqlExpr.Binary
        assertEquals(SqlExpr.Parameter(SqlParameter.Named("key@6")), having.right)
    }

    /** An exposed callback is authoritative, and a suppressed predicate imports nothing. */
    @Test
    fun exposedMapsAndOmittedConditionHaveDistinctSemantics() {
        val context = ReuseParent().select().context
        val field = context.allColumns.first { it.name == "id" }
        val filter = KTableForCondition<ReuseParent>(context.sourceBinding)
        val argument = filter.bindParameter(field, 13, "lookup")
        context.capturePredicate(filter, forHaving = false)
        assertNull(context.where)
        assertEquals(emptyMap(), context.capturedValues)
        val exposed = context.parameterValues
        filter.parameterValues["lookup"] = 19
        filter.addCondition(SqlExpr.Binary(id, SqlBinaryOperator.Equal, argument))
        context.capturePredicate(filter, forHaving = false)
        assertSame(exposed, context.parameterValues)
        assertEquals(19, exposed["lookup"])
        assertSame(field, context.capturedFields["lookup"])
    }

    /** FIR sort columns are already immutable and need no identifier copy at snapshot time. */
    @Test
    fun generatedQualifiedAndUnqualifiedColumnsAreFrozen() {
        for (table in listOf(null, "parent")) {
            val column = CompiledSqlAstCache.column("sortById", 1L, table, "id")
            assertSame(column, column.snapshotReference())
            assertEquals(SqlExpr.Column(table, "id"), column)
        }
    }

    /** A physical column is scoped to a single query even if another query shares its SQL. */
    private fun scalar(field: Field): SelectClause<ReuseParent, KPojo, ReuseParent> {
        val query = SelectClause<ReuseParent, KPojo, ReuseParent>(
            ReuseParent(), projectionType = typeOf<KPojo>(), nullableProjectionType = typeOf<KPojo?>()
        ).cascade(false)
        val capture = PhysicalSelection()
        check(capture.append(projectedColumn(field.columnName, field.name), field))
        query.context.adoptPhysicalSelection(capture)
        return query
    }

    /**
     * A DTO can read a single physical argument without building a label map or cascade set.
     * Once a caller requests those views, repeated reads must retain their identity and
     * subsequent tasks must honor an explicitly replaced output index.
     */
    @OptIn(InternalKronosApi::class)
    @Test
    fun scalarTaskBeforeAndAfterExposingFieldViews() {
        val original = Field("id", "rowId", kType = typeOf<Int>())
        val query = scalar(original)
        val wrapper = SampleMysqlJdbcWrapper()
        fun field() = query.buildForResult(wrapper, typeOf<Int>()).atomicTask.resultColumns["rowId"]?.field
        val capture = requireNotNull(query.context.scalarOutput)
        assertSame(original, field())
        assertSame(capture, query.context.scalarOutput)
        val selected = query.context.selectedFields
        assertSame(selected, query.context.selectedFields)
        assertSame(original, selected.single())
        val index = query.context.selectedFieldsByOutputName
        assertSame(index, query.context.selectedFieldsByOutputName)
        assertSame(original, field())
        val replacement = Field("id", "rowId", kType = typeOf<Long>())
        query.context.selectedFieldsByOutputName = mapOf("rowId" to replacement)
        assertSame(replacement, field())
    }

    /** Qualification replaces the physical items but never loses their original labels. */
    @Test
    fun scalarQualificationAndReplacementKeepIndependentViews() {
        val original = Field("id", "rowId")
        val context = scalar(original).context
        original.name = "edited"
        context.qualifySource("outer")
        assertNull(context.physicalSelection)
        assertSame(original, context.selectedFieldsByOutputName["rowId"])
        assertSame(original, context.selectedFields.single())
        val replacement = Field("name", "name")
        context.setSelectedFields(listOf(replacement))
        assertEquals(setOf("name"), context.selectedFieldsByOutputName.keys)
        assertSame(replacement, context.selectedFields.single())
    }

    /**
     * Promoting the two-column index must preserve the original aliases and order.
     * A later caller may replace an output field without changing the metadata
     * that a previous query task has already handed to an interceptor.
     */
    @OptIn(InternalKronosApi::class)
    @Test
    fun widerConstructorRetainsAliasesAcrossIndexPromotion() {
        val id = Field("user_id", "id", kType = typeOf<Int>())
        val name = Field("display_name", "name", kType = typeOf<String?>())
        val note = Field("user_note", "note", kType = typeOf<String>())
        val capture = PhysicalSelection()
        check(capture.appendColumn(id))
        check(capture.appendColumn(name))
        val pair = capture.fields
        check(capture.appendColumn(Field("raw_value", "raw")))
        check(capture.appendColumn(note))
        capture.close()
        assertEquals(listOf("id", "name"), pair.keys.toList())
        assertEquals(listOf("id", "name", "raw", "note"), capture.fields.keys.toList())

        val query = scalar(id)
        val original = query.resultColumns(capture.fields)
        assertEquals(listOf("id", "name", "note"), original.keys.toList())
        assertSame(id, original["id"]?.field)
        assertEquals(typeOf<String?>(), original["name"]?.type)
        assertSame(note, original["note"]?.field)

        val edited = capture.fields.toMutableMap()
        val replacement = Field("account_id", "accountId", kType = typeOf<Long>())
        edited["id"] = replacement
        val current = query.resultColumns(edited)
        assertSame(replacement, current["id"]?.field)
        assertEquals("id", current["id"]?.columnLabel)
        assertSame(id, original["id"]?.field)
    }

    /** A generated target can supply a missing result type. An untyped constructor cannot. */
    @OptIn(InternalKronosApi::class)
    @Test
    fun scalarResultMetadataMatchesTheGeneralMerge() {
        val generated = ReuseParent().select { [it.id] }
        val untyped = scalar(Field("id", "id"))
        val capture = requireNotNull(untyped.context.scalarOutput)
        assertEquals(emptyMap(), untyped.resultColumns(scalar = capture))
        assertEquals(generated.resultColumns(capture.fields), generated.resultColumns(scalar = capture))
        val alias = requireNotNull(scalar(Field("id", "another", kType = typeOf<Int>())).context.scalarOutput)
        assertEquals(generated.resultColumns(alias.fields), generated.resultColumns(scalar = alias))
        val custom = object : Field("id", "id") {}
        assertNull(scalar(custom).context.scalarOutput)
    }
}
