/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.skip
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable

@Table("page_parent")
data class StaticPageParent(var id: Int = 0) : KPojo

@Table("page_child")
data class StaticPageChild(var parentId: Int = 0, var name: String = "") : KPojo

data class PageCard(val id: Int)
data class JoinedPageCard(val id: Int, val name: String)

private val db = CompilerTestDataSourceWrapper

/** Verify actual JVM field identity, rather than just equality with the runtime SQL cache. */
private fun pages(): List<SqlLimit> {
    val anchor = StaticPageParent::class.java
    val prefix = anchor.name.removeSuffix(anchor.simpleName)
    val holder = Class.forName(prefix + "\$KronosSql\$" + anchor.simpleName, true, anchor.classLoader)
    return holder.declaredFields.filter { it.type == SqlLimit::class.java }.map {
        it.isAccessible = true
        it.get(null) as SqlLimit
    }
}

private fun checkStatic(actual: SqlLimit?, expected: SqlLimit, nodes: List<SqlLimit>) {
    check(actual == expected) { "Expected $expected, found $actual" }
    check(nodes.any { it === actual }) { "Limit was rebuilt: $actual" }
}

/** Both page directions, standalone limits, constructor projections, joins and unions use real nodes. */
private fun checkStaticQueries(nodes: List<SqlLimit>) {
    val row = StaticPageParent()
    val forward = row.select().skip(6).take(3).toSqlQuery(db) as SqlQuery.Select
    checkStatic(forward.limit, SqlLimit.limit(3, 6), nodes)
    val reverse = row.select { PageCard(it.id) }.take(0).skip(0).build(db).atomicTask.statement as SqlQuery.Select
    checkStatic(reverse.limit, SqlLimit.limit(0, 0), nodes)
    val fetchOnly = row.select().take(8).toSqlQuery(db) as SqlQuery.Select
    val offsetOnly = row.select().skip(0).toSqlQuery(db) as SqlQuery.Select
    checkStatic(fetchOnly.limit, SqlLimit.limit(8), nodes)
    checkStatic(offsetOnly.limit, SqlLimit(offset = SqlExpr.NumberLiteral("0")), nodes)

    val joined = row.join(StaticPageChild()) { parent, child ->
        innerJoin { parent.id == child.parentId }.select { [parent.id, child.name] }
    }.take(2).skip(4).toSqlQuery(db) as SqlQuery.Select
    checkStatic(joined.limit, SqlLimit.limit(2, 4), nodes)
    val card = row.join(StaticPageChild()) { parent, child ->
        innerJoin { parent.id == child.parentId }.select { JoinedPageCard(parent.id, child.name) }
    }.skip(5).take(9).build(db).atomicTask.statement as SqlQuery.Select
    checkStatic(card.limit, SqlLimit.limit(9, 5), nodes)
    val union = (row.select() unionAll StaticPageParent().select()).take(7).skip(2).toSqlQuery(db) as SqlQuery.Set
    checkStatic(union.limit, SqlLimit.limit(7, 2), nodes)
}

private class PendingPage {
    val events = mutableListOf<String>()
    val source get() = StaticPageParent().select().also { events.add("source") }
    val size get() = 11.also { events.add("size") }
    val offset get() = 9.also { events.add("offset") }
}

/** An extension on KSelectable starts a derived query. A count getter must be evaluated on every call. */
private fun checkDynamicQueries() {
    val pending = PendingPage()
    val clause = pending.source.skip(pending.offset).take(2).skip(3).take(pending.size)
    check(pending.events == listOf("source", "offset", "size"))
    val source: KSelectable<StaticPageParent> = clause
    val outer = source.skip(11).take(17).toSqlQuery(db) as SqlQuery.Select
    check(outer.limit == SqlLimit.limit(17, 11))
    val inner = (outer.from.single() as SqlTable.Subquery).query as SqlQuery.Select
    check(inner.limit == SqlLimit.limit(2, 12))

    // Collapsing a pair must still evaluate its receiver once and preserve earlier row caps.
    val small = pending.source.take(1)
    check(small.skip(3).take(20) === small)
    check((small.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(1, 3))
    val fromGetter = pending.source.skip(4).take(6)
    check((fromGetter.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(6, 4))
    check(pending.events == listOf("source", "offset", "size", "source", "source"))

    // The earlier successful call is visible if the following negative literal throws.
    val rejected = pending.source
    check(runCatching { rejected.skip(13).take(-1) }.exceptionOrNull() is IllegalArgumentException)
    val prior = rejected.toSqlQuery(db) as SqlQuery.Select
    check(prior.limit == SqlLimit(offset = SqlExpr.NumberLiteral("13")))
}

fun box(): String {
    checkStaticQueries(pages())
    checkDynamicQueries()
    return "OK"
}
