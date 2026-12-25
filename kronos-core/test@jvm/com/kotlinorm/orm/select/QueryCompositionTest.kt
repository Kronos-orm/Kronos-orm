/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.select

import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.subquery.SubqueryOrder
import com.kotlinorm.beans.subquery.SubqueryUser
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.testutils.MysqlTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class QueryCompositionTest : MysqlTestBase() {
    /**
     * An outer page on a generic selectable must leave the already ordered inner
     * page available for reuse. Validate the SQL tree to distinguish the two offsets
     * and ensure the outer transform does not consume the inner query's row budget.
     */
    @Test
    fun `generic pagination wraps the source without mutating its page`() {
        val source: KSelectable<SubqueryUser> = SubqueryUser().select().orderBy { it.id }.skip(4).take(8)
        val original = source.toSqlQuery()
        val skipped = assertIs<SqlQuery.Select>(source.skip(2).take(3).toSqlQuery())
        val taken = assertIs<SqlQuery.Select>(source.take(1).toSqlQuery())

        // Each independent child reads the same source, even after a rejected transformation.
        assertEquals(SqlLimit.limit(3, 2), skipped.limit)
        assertEquals(SqlLimit.limit(1), taken.limit)
        assertEquals(original, assertIs<SqlTable.Subquery>(skipped.from.single()).query)
        assertEquals(original, assertIs<SqlTable.Subquery>(taken.from.single()).query)
        assertFailsWith<IllegalArgumentException> { source.take(-1) }
        assertFailsWith<IllegalArgumentException> { source.skip(-1) }
        assertEquals(original, source.toSqlQuery())
    }

    @Test
    fun `offset overflow is rejected instead of wrapping to a negative position`() {
        val offset = SqlLimit(offset = SqlExpr.NumberLiteral((Long.MAX_VALUE - 1).toString()))
        val last = offset.skipping(1)
        assertEquals(SqlExpr.NumberLiteral(Long.MAX_VALUE.toString()), last.offset)
        assertFailsWith<IllegalArgumentException> { last.skipping(1) }
        assertEquals(last, last.skipping(0))
    }

    /**
     * The two id fields share a physical name. Their source qualifiers disambiguate
     * them and the explicit ascending override applies only to the second expression.
     * A rejected sort must not clear a previous valid ordering.
     */
    @Test
    fun `joined descending order preserves source identity and explicit overrides`() {
        val joined = SubqueryUser().join(SubqueryOrder()) { user, order ->
            innerJoin { user.id == order.userId }
                .select { [user.name, order.status] }
                .orderByDesc { [user.id, order.id.asc()] }
        }
        val statement = assertIs<SqlQuery.Select>(joined.toSqlQuery())
        val columns = statement.orderBy.map { assertIs<SqlExpr.Column>(it.expr) }
        assertEquals(listOf("tb_subquery_user", "tb_subquery_order"), columns.map { it.tableName })
        assertEquals(listOf(SqlOrdering.Desc, SqlOrdering.Asc), statement.orderBy.map { it.ordering })

        // A nullable callback can reach the DSL from dynamic query composition.
        assertFailsWith<EmptyFieldsException> { joined.orderByDesc(null) }
        assertEquals(statement, joined.toSqlQuery())
    }

    /** Bare UNION labels use ascending order and match the explicit pair overload. */
    @Test
    fun unionBareLabelsSortAscendingInDeclarationOrder() {
        val query = SubqueryUser().select() unionAll SubqueryUser().select()
        val bare = assertIs<SqlQuery.Set>(query.orderBy("name", "id").toSqlQuery())
        val pairs = query.orderBy("name" to SqlOrdering.Asc, "id" to SqlOrdering.Asc).toSqlQuery()
        assertEquals(listOf("name", "id"), bare.orderBy.map { assertIs<SqlExpr.Column>(it.expr).columnName })
        assertEquals(listOf(SqlOrdering.Asc, SqlOrdering.Asc), bare.orderBy.map { it.ordering })
        assertEquals(pairs, bare)
    }

    /**
     * Sort output labels only once after combining the branches. Replacing the order
     * should affect neither branch nor the pagination applied to the complete union.
     */
    @Test
    fun `union sorting replaces its tail but keeps branch bindings and pagination`() {
        val first = SubqueryUser().select().where { it.id == 1 }
        val second = SubqueryUser().select().where { it.id == 2 }
        val query = (first unionAll second).orderBy("name" to SqlOrdering.Asc).skip(3).take(4)
        val before = assertIs<SqlQuery.Set>(query.toSqlQuery())
        val after = assertIs<SqlQuery.Set>(query.orderByDesc("name", "id").toSqlQuery())

        // The old order is replaced rather than prepended to the new pair.
        assertEquals(listOf("name", "id"), after.orderBy.map { assertIs<SqlExpr.Column>(it.expr).columnName })
        assertEquals(listOf(SqlOrdering.Desc, SqlOrdering.Desc), after.orderBy.map { it.ordering })
        assertEquals(before.copy(orderBy = after.orderBy), after)
        assertEquals(mapOf("id" to 1, "id@1" to 2), query.build().atomicTask.paramMap)
    }
}
