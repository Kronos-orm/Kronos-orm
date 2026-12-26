/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.ColumnType
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.annotations.UnsafeProjectionOverride
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.dsl.SourceIdentityScope
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.functions.compiledAll
import com.kotlinorm.functions.compiledColumn
import com.kotlinorm.functions.compiledExcept
import com.kotlinorm.functions.compiledSort
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testfixtures.entities.UserRelation
import com.kotlinorm.testutils.normalizeSql
import com.kotlinorm.testutils.MysqlTestBase
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.wrappers.SampleSqliteJdbcWrapper
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SelectFromSourceIdentityTest : MysqlTestBase() {
    /**
     * Correlating a nested row may introduce an alias after earlier JOIN fields
     * have already been read. Keep that alias when control returns to the JOIN,
     * but never apply it to an equal-valued object outside the query.
     */
    @Test
    fun joinedSourceKeepsItsAliasAfterNestedFailure() {
        val customer = SourceIdentityCustomer(id = 7)
        val invoice = SourceIdentityInvoice()
        val child = customer.copy()
        val parent = SourceIdentityScope.frame(listOf(customer, invoice))
        val inner = SourceIdentityScope.frame(listOf(child, SourceIdentityInvoice()))
        SourceIdentityScope.withFrame(parent) {
            assertEquals(customer.__tableName, SourceIdentityScope.resolveTableName(customer, "fallback"))
            assertFailsWith<IllegalStateException> {
                SourceIdentityScope.withFrame(inner) {
                    assertEquals("source_identity_customer__k1", SourceIdentityScope.resolveTableName(customer, "fallback"))
                    assertEquals("source_identity_customer__k2", SourceIdentityScope.resolveTableName(child, "fallback"))
                    error("abort inner query")
                }
            }
            // The inner frame is gone, but the alias it assigned to its parent remains.
            assertEquals("source_identity_customer__k1", SourceIdentityScope.resolveTableName(customer, "fallback"))
            assertEquals("fallback", SourceIdentityScope.resolveTableName(child, "fallback"))
            assertEquals(invoice.__tableName, SourceIdentityScope.resolveTableName(invoice, "fallback"))
        }
        assertEquals("fallback", SourceIdentityScope.resolveTableName(customer, "fallback"))
    }

    /** Repeating the same reference uses the first source index, including in nested scopes. */
    @Test
    fun repeatedSourceInTwoFramesUsesInnermostIndex() {
        val source = SourceIdentityCustomer()
        val parent = SourceIdentityScope.frame(listOf(source, source))
        val child = SourceIdentityScope.frame(listOf(source.copy(), source))
        SourceIdentityScope.withFrame(parent) {
            assertEquals("source_identity_customer__k1", SourceIdentityScope.resolveTableName(source, "fallback"))
            SourceIdentityScope.withFrame(child) {
                assertEquals("source_identity_customer__k2", SourceIdentityScope.resolveTableName(source, "fallback"))
            }
            assertEquals("source_identity_customer__k1", SourceIdentityScope.resolveTableName(source, "fallback"))
        }
    }

    /** Independent ON and SELECT exports must observe current values and retain last-write order. */
    @Test
    fun joinedSourceValuesDetachBeforeMergingEvenWhenLaterValuesAreNull() {
        val first = SourceIdentityCustomer(id = 1, name = "before")
        val second = SourceIdentityCustomer(id = 2)
        val state = tableJoinState(first, second)
        val on = state.captureSourceValues()
        assertEquals(mapOf<String, Any?>("id" to 2, "name" to null), on)
        second.name = "after"
        on["id"] = 3
        val selection = state.captureSourceValues()
        assertEquals(mapOf<String, Any?>("id" to 2, "name" to "after"), selection)
        selection["name"] = "edited"
        assertNull(on["name"])
        assertEquals("before", first.name)
        assertEquals("after", second.name)
    }

    @Test
    fun compiledColumnsPreserveSelfJoinAliasesWithoutChangingMetadata() {
        val first = SourceIdentityCustomer()
        val second = SourceIdentityCustomer()
        val physical = first.__tableName
        SourceIdentityScope.withFrame(SourceIdentityScope.frame(listOf(first, second))) {
            val a = compiledColumn(first, "id")
            val b = compiledColumn(second, "id")
            assertNotEquals(a.tableName, b.tableName)
            assertEquals(a.tableName, compiledColumn(first, "name").tableName)
        }
        assertEquals(physical, compiledColumn(second, "id").tableName)
    }

    /**
     * A whole-row recorder must assign the same source alias as an explicit field
     * recorder. Check projection, exclusion and ordering within one self-join frame.
     */
    @Test
    fun wholeRowRecordersUseJoinedSourceAliases() {
        val first = SourceIdentityCustomer()
        val second = SourceIdentityCustomer()
        val frame = SourceIdentityScope.frame(listOf(first, second))
        val selection = KTableForSelect<SourceIdentityCustomer>()
        val exclusion = KTableForSelect<SourceIdentityCustomer>()
        val sort = KTableForSort<SourceIdentityCustomer>()
        SourceIdentityScope.withFrame(frame) {
            // Different objects of the same entity type must keep distinct aliases.
            compiledAll(selection, first)
            compiledExcept(exclusion, first, "id")
            compiledSort(sort, second, "desc")
            assertTrue(selection.fields.isNotEmpty())
            assertTrue(exclusion.fields.isNotEmpty())
            assertTrue(sort.sortedItems.isNotEmpty())
            assertEquals(setOf(frame.aliasForSource(first)), selection.fields.map { it.tableName }.toSet())
            assertEquals(setOf(frame.aliasForSource(first)), exclusion.fields.map { it.tableName }.toSet())
            assertEquals(
                setOf(frame.aliasForSource(second)),
                sort.sortedItems.map { (it as KTableForSort.SortItem.FieldItem).field.tableName }.toSet()
            )
        }
    }

    /**
     * Use the live second source for class-qualified fields in both read clauses.
     * Its constructor requires arguments and the first source also has a name
     * field. Reading the wrong metadata would lose both the table and the options.
     */
    @Test
    fun qualifiedJoinedFieldDoesNotRequireAProviderConstructor() {
        val customer = SourceIdentityCustomer()
        val label = RequiredJoinedLabel(1, "example")
        val query = customer.join(label) { first, second ->
            innerJoin { first.id == second.id }
                .select { [first.name] }
                .groupBy { [first.name, RequiredJoinedLabel::name] }
                .orderBy { (RequiredJoinedLabel::name).desc() }
        }
        val group = query.context.groupByFields.single { it.tableName == label.__tableName }
        val order = query.context.orderByItems.single() as KTableForSort.SortItem.FieldItem
        // Both recorders must retain the real column definition and type metadata.
        for (field in listOf(group, order.field)) {
            assertEquals(label.__tableName, field.tableName)
            assertEquals("required_label", field.columnName)
            assertEquals(KColumnType.VARCHAR, field.type)
            assertEquals(48, field.length)
            assertEquals(typeOf<String>(), field.kType)
        }
    }

    // Infer the generated property type without executing a query.
    private inline fun <reified T> fieldType(@Suppress("UNUSED_PARAMETER") field: () -> T) = typeOf<T>()

    @Test
    fun joinProjectionNullabilityFollowsOperandPositionInSelfJoins() {
        val inner = OuterJoinRow().join(OuterJoinRow()) { a, b ->
            innerJoin { a.id == b.id }.select { [a.id, b.id.alias("otherId")] }
        }
        assertEquals(typeOf<Int>(), fieldType { inner.toList().first().otherId })
        val left = OuterJoinRow().join(OuterJoinRow()) { a, b ->
            leftJoin { a.id == b.id }.select { [a.id, b.id.alias("otherId")] }
        }
        val right = OuterJoinRow().join(OuterJoinRow()) { a, b ->
            rightJoin { a.id == b.id }.select { [a.id, b.id.alias("otherId")] }
        }
        val full = OuterJoinRow().join(OuterJoinRow()) { a, b ->
            fullJoin { a.id == b.id }.select { [a.id, b.id.alias("otherId")] }
        }
        assertEquals(typeOf<Int>(), fieldType { left.toList().first().id })
        assertEquals(typeOf<Int?>(), fieldType { left.toList().first().otherId })
        assertEquals(typeOf<Int?>(), fieldType { right.toList().first().id })
        assertEquals(typeOf<Int>(), fieldType { right.toList().first().otherId })
        assertEquals(typeOf<Int?>(), fieldType { full.toList().first().id })
        assertEquals(typeOf<Int?>(), fieldType { full.toList().first().otherId })
    }

    @Test
    fun localJoinAliasesPreserveOptionalColumnsAndPredicates() {
        val left = OuterJoinRow().join(OuterJoinRow()) { a, b ->
            val joined = leftJoin { a.id == b.id }
            val source = joined
            val projected = source.select { [a.id, b.id.alias("otherId")] }
            projected.where { b.id != 1 }
        }
        val right = OuterJoinRow().join(OuterJoinRow()) { a, b ->
            val source = rightJoin { a.id == b.id }
            source.select { [a.id, b.id.alias("otherId")] }
        }
        assertEquals(typeOf<Int>(), fieldType { left.toList().first().id })
        assertEquals(typeOf<Int?>(), fieldType { left.toList().first().otherId })
        assertEquals(typeOf<Int?>(), fieldType { right.toList().first().id })
        assertEquals(typeOf<Int>(), fieldType { right.toList().first().otherId })
        val (sql, _) = left.build(SampleSqliteJdbcWrapper)
        assertTrue(sql.contains("""WHERE "outer_join_row__k2"."id" IS NOT :id"""), sql)
    }

    @Test
    fun `runtime metadata retains the exact generated KType used by its caches`() {
        val source = SourceIdentityCustomer()

        val metadata = source.resolveRuntimeMetadata()

        assertSame(source.__kType, metadata.kType)
        assertTrue(metadata.allFields.isNotEmpty())
    }

    @Test
    fun `resolver falls back when receiver or active frames do not identify the source`() {
        val source = SourceIdentityCustomer()
        val sameValuesButDifferentIdentity = SourceIdentityCustomer()

        assertEquals("declared_table", SourceIdentityScope.resolveTableName(Any(), "declared_table"))
        assertEquals("declared_table", SourceIdentityScope.resolveTableName(source, "declared_table"))

        val frame = SourceIdentityScope.frame(listOf(source))
        SourceIdentityScope.withFrame(frame) {
            assertEquals(
                "declared_table",
                SourceIdentityScope.resolveTableName(sameValuesButDifferentIdentity, "declared_table")
            )
            assertTrue(frame.contains(source))
            assertFalse(frame.contains(sameValuesButDifferentIdentity))
            assertSame(source, frame.sourceOf(source)?.pojo)
            assertNull(frame.sourceOf(sameValuesButDifferentIdentity))
        }

        assertEquals("declared_table", SourceIdentityScope.resolveTableName(source, "declared_table"))
    }

    @Test
    fun `frame aliases preserve identity reserved names and unique table mappings`() {
        val customer = SourceIdentityCustomer()
        val firstInvoice = SourceIdentityInvoice()
        val secondInvoice = SourceIdentityInvoice()
        val unknownInvoice = SourceIdentityInvoice()
        val frame = SourceIdentityScope.frame(listOf(customer, firstInvoice, secondInvoice))

        assertNull(frame.aliasForSource(customer))
        assertNull(frame.aliasForSource(unknownInvoice))
        assertEquals(
            "source_identity_customer__k3",
            frame.aliasFor(customer, setOf("source_identity_customer__k1", "source_identity_customer__k2"))
        )
        assertEquals("source_identity_customer__k3", frame.existingAliasFor(customer))
        assertEquals("source_identity_invoice__k2", frame.aliasForSource(firstInvoice))
        assertEquals("source_identity_invoice__k3", frame.aliasForSource(secondInvoice))
        assertEquals("source_identity_invoice__k4", frame.aliasFor(unknownInvoice))
        assertTrue(frame.hasPhysicalTable("source_identity_invoice"))
        assertTrue(frame.hasDuplicatePhysicalTable("source_identity_invoice"))
        assertFalse(frame.hasDuplicatePhysicalTable("source_identity_customer"))
        assertTrue(frame.hasAliasForPhysicalTable("source_identity_customer"))
        assertEquals(
            setOf(
                "source_identity_customer__k3",
                "source_identity_invoice__k2",
                "source_identity_invoice__k3",
                "source_identity_invoice__k4"
            ),
            frame.allAliases().toSet()
        )
        assertEquals(
            mapOf("source_identity_customer" to "source_identity_customer__k3"),
            frame.aliasesByTableName()
        )
    }

    @Test
    fun `blank captured table name uses declared name and current runtime name for aliases`() {
        val source = MutableSourceIdentityPojo("")
        val frame = SourceIdentityScope.frame(listOf(source))

        SourceIdentityScope.withFrame(frame) {
            assertEquals("declared_table", SourceIdentityScope.resolveTableName(source, "declared_table"))
        }

        source.__tableName = "runtime_table"
        assertEquals("runtime_table__k1", frame.aliasFor(source))
        assertEquals("runtime_table__k1", frame.aliasForSource(source))
        assertEquals(mapOf("" to "runtime_table__k1"), frame.aliasesByTableName())
    }

    @Test
    fun `nested same-table frame reserves outer alias for the inner source`() {
        val outer = SourceIdentityInvoice()
        val inner = SourceIdentityInvoice()
        val outerFrame = SourceIdentityScope.frame(listOf(outer))
        val innerFrame = SourceIdentityScope.frame(listOf(inner))

        SourceIdentityScope.withFrame(outerFrame) {
            SourceIdentityScope.withFrame(innerFrame) {
                assertEquals(
                    "source_identity_invoice__k1",
                    SourceIdentityScope.resolveTableName(outer, outer.__tableName)
                )
                assertEquals(
                    "source_identity_invoice__k2",
                    SourceIdentityScope.resolveTableName(inner, inner.__tableName)
                )
            }
        }

        assertEquals("source_identity_invoice__k1", outerFrame.existingAliasFor(outer))
        assertEquals("source_identity_invoice__k2", innerFrame.existingAliasFor(inner))
    }

    /**
     * Reproduce a left-to-right comparison with the joined row on the right.
     * No further access to the inner row occurs before the planner needs its alias.
     */
    @Test
    fun `last outer read reserves both correlated aliases`() {
        val outer = SourceIdentityInvoice()
        val inner = SourceIdentityInvoice()
        val parent = SourceIdentityScope.frame(listOf(SourceIdentityCustomer(), outer))
        val child = SourceIdentityScope.frame(listOf(inner))

        SourceIdentityScope.withFrame(parent) {
            SourceIdentityScope.withFrame(child) {
                // The first operand is still an ordinary physical table reference.
                assertEquals(inner.__tableName, SourceIdentityScope.resolveTableName(inner, inner.__tableName))
                assertEquals("source_identity_invoice__k2", SourceIdentityScope.resolveTableName(outer, outer.__tableName))
            }
        }
        assertEquals("source_identity_invoice__k1", child.existingAliasFor(inner))
    }

    @Test
    fun `equal self-join instances retain distinct identity aliases`() {
        val left = JoinIdentityRow(id = 1)
        val right = JoinIdentityRow(id = 1)
        val statement = left.join(right) { first, second ->
            innerJoin { first.id == second.parentId }
                .select { [first.id, second.parentId] }
        }.toSqlQuery() as SqlQuery.Select

        val join = statement.from.single() as SqlTable.Join
        val leftTable = join.left as SqlTable.Ident
        val rightTable = join.right as SqlTable.Ident

        assertNotEquals(leftTable.alias, rightTable.alias)
        assertEquals("join_identity_row__k1", leftTable.alias?.alias)
        assertEquals("join_identity_row__k2", rightTable.alias?.alias)
        assertSame(left, left)
        assertSame(right, right)
    }

    @OptIn(UnsafeProjectionOverride::class)
    @Test
    fun `nested source rebinding reserves aliases across the final leaf set`() {
        val nestedLeft = JoinIdentityRow(id = 2)
        val nestedRight = JoinIdentityRow(id = 3)
        val nested = nestedLeft.join(nestedRight) { first, second ->
            innerJoin { first.id == second.parentId }
        }
        val root = JoinIdentityRow(id = 1)
        val statement = root.join(nested) { first, second, third ->
            leftJoin { first.id == second.parentId }
                .select { [first.id, second.id, third.id] }
        }.toSqlQuery() as SqlQuery.Select

        val outer = statement.from.single() as SqlTable.Join
        val inner = outer.right as SqlTable.Join
        val aliases = listOf(outer.left, inner.left, inner.right)
            .map { (it as SqlTable.Ident).alias?.alias }

        assertEquals(
            listOf(
                "join_identity_row__k1",
                "join_identity_row__k2",
                "join_identity_row__k3"
            ),
            aliases
        )
    }

    @Test
    fun `source identity frame resolves by object identity rather than table name`() {
        val first = JoinIdentityRow()
        val second = JoinIdentityRow()
        val frame = SourceIdentityScope.frame(listOf(first, second))

        assertTrue(frame.contains(first))
        assertTrue(frame.contains(second))
        assertEquals("join_identity_row__k1", frame.aliasForSource(first))
        assertEquals("join_identity_row__k2", frame.aliasForSource(second))
    }

    @Test
    fun `same-table correlated subquery keeps inner and both outer aliases distinct`() {
        val root = UserRelation()
        val outer = UserRelation()
        val inner = UserRelation()

        val task = root.join(outer) { first, second ->
            innerJoin { first.id == second.id2 }
                .select()
                .where {
                    exists(
                        inner.select().where { nested ->
                            nested.username == first.username && nested.gender > second.gender
                        }
                    )
                }
        }.build(SampleSqliteJdbcWrapper).atomicTask

        val expected = """
            SELECT "user_relation__k1"."id", "user_relation__k1"."username",
                "user_relation__k1"."gender", "user_relation__k1"."id2"
            FROM "user_relation" AS "user_relation__k1"
            INNER JOIN "user_relation" AS "user_relation__k2"
                ON "user_relation__k1"."id" = "user_relation__k2"."id2"
            WHERE EXISTS (SELECT "id", "username", "gender", "id2" FROM "user_relation"
                WHERE "user_relation"."username" = "user_relation__k1"."username"
                    AND "user_relation"."gender" > "user_relation__k2"."gender")
        """.trimIndent()

        assertEquals(expected.normalizeSql(), task.sql.normalizeSql())
        assertFalse(task.sql.normalizeSql().contains("\"user_relation\".\"gender\" > \"user_relation\".\"gender\""))
    }

    @Test
    fun `correlated subquery through joined source reserves the outer joined alias`() {
        val customer = SourceIdentityCustomer()
        val outerInvoice = SourceIdentityInvoice()
        val innerInvoice = SourceIdentityInvoice()

        val task = customer.join(outerInvoice) { outerCustomer, outer ->
            innerJoin { outerCustomer.id == outer.customerId }
                .select { outerCustomer.id }
                .where {
                    exists(
                        innerInvoice.select().where { inner ->
                            inner.customerId == outerCustomer.id && inner.amount > outer.amount
                        }
                    )
                }
        }.build(SampleSqliteJdbcWrapper).atomicTask

        val expected = """
            SELECT "source_identity_customer"."id" AS "id"
            FROM "source_identity_customer"
            INNER JOIN "source_identity_invoice" AS "source_identity_invoice__k2"
                ON "source_identity_customer"."id" = "source_identity_invoice__k2"."customer_id"
            WHERE EXISTS (SELECT "source_identity_invoice__k1"."id",
                "source_identity_invoice__k1"."customer_id" AS "customerId",
                "source_identity_invoice__k1"."amount", "source_identity_invoice__k1"."status"
                FROM "source_identity_invoice" AS "source_identity_invoice__k1"
                WHERE "source_identity_invoice__k1"."customer_id" = "source_identity_customer"."id"
                    AND "source_identity_invoice__k1"."amount" > "source_identity_invoice__k2"."amount")
        """.trimIndent()

        assertEquals(expected.normalizeSql(), task.sql.normalizeSql())
        assertFalse(
            task.sql.normalizeSql()
                .contains("\"source_identity_invoice\".\"amount\" > \"source_identity_invoice\".\"amount\"")
        )
    }

    @Test
    fun `late correlated alias rewrites early fields through pagination snapshots`() {
        val customer = SourceIdentityCustomer()
        val outerInvoice = SourceIdentityInvoice()
        val innerInvoice = SourceIdentityInvoice()

        val query = customer.join(outerInvoice) { outerCustomer, outer ->
            innerJoin { outerCustomer.id == outer.customerId }
                .select { outer.amount }
                .where { outer.status == 1 }
                .orderBy { outer.id.desc() }
                .where {
                    exists(
                        innerInvoice.select().where { inner ->
                            inner.customerId == outerCustomer.id && inner.amount > outer.amount
                        }
                    )
                }
        }

        val baseTask = query.build(SampleSqliteJdbcWrapper).atomicTask
        val pageTask = query.page(1, 5).build(SampleSqliteJdbcWrapper).atomicTask
        val cursorTask = query.cursor(2).build(SampleSqliteJdbcWrapper).atomicTask
        val baseSql = """
            SELECT "source_identity_invoice__k2"."amount" AS "amount"
            FROM "source_identity_customer"
            INNER JOIN "source_identity_invoice" AS "source_identity_invoice__k2"
                ON "source_identity_customer"."id" = "source_identity_invoice__k2"."customer_id"
            WHERE "source_identity_invoice__k2"."status" = :status
                AND EXISTS (SELECT "source_identity_invoice__k1"."id",
                    "source_identity_invoice__k1"."customer_id" AS "customerId",
                    "source_identity_invoice__k1"."amount", "source_identity_invoice__k1"."status"
                    FROM "source_identity_invoice" AS "source_identity_invoice__k1"
                    WHERE "source_identity_invoice__k1"."customer_id" = "source_identity_customer"."id"
                        AND "source_identity_invoice__k1"."amount" > "source_identity_invoice__k2"."amount")
            ORDER BY "source_identity_invoice__k2"."id" DESC
        """.trimIndent().normalizeSql()
        val cursorSql = """
            SELECT "source_identity_invoice__k2"."amount" AS "amount",
                "source_identity_invoice__k2"."id" AS "__kronos_cursor_id",
                "source_identity_customer"."id" AS "__kronos_cursor_id_1"
            FROM "source_identity_customer"
            INNER JOIN "source_identity_invoice" AS "source_identity_invoice__k2"
                ON "source_identity_customer"."id" = "source_identity_invoice__k2"."customer_id"
            WHERE "source_identity_invoice__k2"."status" = :status
                AND EXISTS (SELECT "source_identity_invoice__k1"."id",
                    "source_identity_invoice__k1"."customer_id" AS "customerId",
                    "source_identity_invoice__k1"."amount", "source_identity_invoice__k1"."status"
                    FROM "source_identity_invoice" AS "source_identity_invoice__k1"
                    WHERE "source_identity_invoice__k1"."customer_id" = "source_identity_customer"."id"
                        AND "source_identity_invoice__k1"."amount" > "source_identity_invoice__k2"."amount")
            ORDER BY "source_identity_invoice__k2"."id" DESC,
                "source_identity_customer"."id" ASC LIMIT 3
        """.trimIndent().normalizeSql()

        assertEquals(baseSql, baseTask.sql.normalizeSql())
        assertEquals("$baseSql LIMIT 5 OFFSET 0", pageTask.sql.normalizeSql())
        assertEquals(cursorSql, cursorTask.sql.normalizeSql())
        listOf(baseTask, pageTask, cursorTask).forEach { task ->
            assertFalse(task.sql.contains("\"source_identity_invoice\".\""))
        }
    }
}

@Table("source_identity_customer")
data class SourceIdentityCustomer(
    @PrimaryKey var id: Int? = null,
    var name: String? = null
) : KPojo

@Table("source_identity_invoice")
data class SourceIdentityInvoice(
    @PrimaryKey var id: Int? = null,
    var customerId: Int? = null,
    var amount: Int? = null,
    var status: Int? = null
) : KPojo

private class MutableSourceIdentityPojo(
    override var __tableName: String
) : KPojo

@Table("outer_join_row")
data class OuterJoinRow(@PrimaryKey var id: Int = 0) : KPojo


@Table("source_identity_required_joined_label")
data class RequiredJoinedLabel(
    val id: Int,
    @Column("required_label")
    @ColumnType(KColumnType.VARCHAR, length = 48)
    val name: String
) : KPojo
