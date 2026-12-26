/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.take
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable

@Table("page_entry")
data class PageEntry(var id: Int = 0) : KPojo

private val db = CompilerTestDataSourceWrapper

/** Distinguish literals emitted by JVM IR from equal pages produced by the runtime cache. */
private fun literalPages(): List<SqlLimit> {
    val owner = PageEntry::class.java
    val holder = Class.forName("\$KronosSql\$PageEntry", true, owner.classLoader)
    return holder.declaredFields.filter { it.type == SqlLimit::class.java }.map {
        it.isAccessible = true
        it.get(null) as SqlLimit
    }
}

/** Repeated calls of the same kind cannot be collapsed into an adjacent skip/take pair. */
private fun accumulatedBounds() {
    val row = PageEntry()
    val combined = row.select().take(13).skip(17).build(db).atomicTask
    val literal = (combined.statement as SqlQuery.Select).limit
    check(literal == SqlLimit.limit(13, 17))
    check(literalPages().any { it === literal })
    check(combined.sql.endsWith("LIMIT 13 OFFSET 17")) { combined.sql }

    val bounded = row.select().take(4).take(16).skip(6).skip(5)
    check((bounded.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(4, 11))
    check(bounded.take(0).skip(3) === bounded)
    check((bounded.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(0, 14))

    // The offset outgrows Int although each individual count is an Int.
    val large = row.select().skip(Int.MAX_VALUE).skip(Int.MAX_VALUE).take(7)
    val page = (large.toSqlQuery(db) as SqlQuery.Select).limit
    check(page == SqlLimit.limit(7).copy(offset = SqlExpr.NumberLiteral("4294967294")))
}

/** A getter between two literal calls can inspect the query and change the next page. */
private fun dynamicBounds() {
    val query = PageEntry().select()
    val observed = mutableListOf<SqlLimit?>()
    fun next(value: Int): Int {
        observed.add((query.toSqlQuery(db) as SqlQuery.Select).limit)
        return value
    }
    query.skip(2).take(next(8)).skip(next(3)).take(6)
    check(observed == listOf(SqlLimit(offset = SqlExpr.NumberLiteral("2")), SqlLimit.limit(8, 2)))
    check((query.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(6, 5))
    // A modifier splits the pair. No call can move the offset across it.
    val separated = PageEntry().select().skip(9).orderBy { it.id }.take(2).build(db).atomicTask
    check(separated.sql.endsWith("LIMIT 2 OFFSET 9")) { separated.sql }
}

/** Validation failures preserve previous mutations and must not evaluate later arguments. */
private fun rejectedBounds() {
    val query = PageEntry().select()
    var reads = 0
    fun next(): Int = (++reads)
    val negative = runCatching { query.take(12).skip(-2).take(next()) }.exceptionOrNull()
    check(negative is IllegalArgumentException && reads == 0)
    check((query.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(12))

    val failure = IllegalStateException("unavailable count")
    fun fail(): Int = throw failure
    val thrown = runCatching { query.skip(4).take(fail()).skip(next()) }.exceptionOrNull()
    check(thrown === failure && reads == 0)
    check((query.toSqlQuery(db) as SqlQuery.Select).limit == SqlLimit.limit(12, 4))
}

/** Identical method names on an unrelated final type must preserve its own semantics. */
private class PageLog {
    val entries = mutableListOf<Int>()
    fun take(value: Int) = apply { entries.add(value) }
    fun skip(value: Int) = apply { entries.add(-value) }
}

/** An extension on KSelectable creates a separate outer page, even when both counts are literals. */
private fun separateReceivers() {
    val source: KSelectable<PageEntry> = PageEntry().select().skip(5).take(3)
    val outer = source.take(20).skip(7).toSqlQuery(db) as SqlQuery.Select
    val inner = (outer.from.single() as SqlTable.Subquery).query as SqlQuery.Select
    check(outer.limit == SqlLimit.limit(20, 7))
    check(inner.limit == SqlLimit.limit(3, 5))
    check(PageLog().take(8).skip(4).entries == listOf(8, -4))
}

fun box(): String {
    accumulatedBounds()
    dynamicBounds()
    rejectedBounds()
    separateReceivers()
    return "OK"
}
