/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.table.SqlTable

@Table("ledger")
data class Ledger(@Column("entry_key") var id: Int = 0) : KPojo

@Table("ledger_detail")
data class Detail(var owner: Int = 0, @Column("item_rank") var rank: Int = 0) : KPojo

private val db = CompilerTestDataSourceWrapper

/** All three callbacks are closed and their receiver arguments are concrete. */
private object Closed {
    fun query(row: Ledger, floor: Int) = row.select()
        .where { it.id > floor }
        .groupBy { it.id }
        .orderByDesc { it.id.asc() }
        .build(db).atomicTask
}

private object Dynamic {
    val visits = mutableListOf<String>()

    // The row is concrete but the result type is unknown, so an extension cannot be specialized.
    fun wildcard(query: SelectClause<Ledger, *, Ledger>, floor: Int) = query
        .where { it.id > floor }
        .groupBy { it.id }
        .orderByDesc { it.id.asc() }
        .build(db).atomicTask

    fun <R : KPojo> generic(query: SelectClause<Ledger, R, Ledger>, floor: Int) = query
        .where { it.id > floor }
        .groupBy { it.id }
        .orderByDesc { it.id.asc() }
        .build(db).atomicTask

    fun effects(row: Ledger, floor: Int) = row.select()
        .where {
            visits += "condition"
            it.id > floor
        }
        .groupBy {
            visits += "group"
            it.id
        }
        .orderByDesc {
            visits += "order"
            it.id.asc()
        }
        .build(db).atomicTask

    // The column name comes from the inner SELECT alias, not Detail.rank's physical mapping.
    fun derived(key: Int) = Ledger(id = 31).join(Detail()) { ledger, detail ->
        leftJoin { ledger.id == detail.owner }
            .select { [ledger.id, detail.rank.alias("detailRank")] }
    }.select { [it.id, it.detailRank] }
        .where { it.detailRank == key }
        .orderBy { it.detailRank }
        .build(db).atomicTask
}

/** Compare JVM linkage as well as SQL. Matching SQL alone does not prove the fallback ran. */
private fun verifyBindings(owner: Class<*>, expected: Boolean) {
    val resource = owner.name.replace('.', '/') + ".class"
    val bytes = checkNotNull(owner.classLoader.getResourceAsStream(resource)).use { it.readBytes() }
    val contents = bytes.toString(Charsets.ISO_8859_1)
    for (name in listOf("bindWhere", "bindGroup", "bindOrder")) {
        check((name in contents) == expected) { "Unexpected $name linkage in $resource" }
    }
}

private fun verifyClauses() {
    verifyBindings(Closed::class.java, true)
    verifyBindings(Dynamic::class.java, false)
    val queries = listOf(
        Closed.query(Ledger(), 11),
        Dynamic.wildcard(Ledger().select(), 12),
        Dynamic.generic(Ledger().select(), 13),
        Dynamic.effects(Ledger(), 14)
    )
    check(Dynamic.visits == listOf("condition", "group", "order"))
    for ((index, task) in queries.withIndex()) {
        val query = task.statement as SqlQuery.Select
        val condition = query.where as SqlExpr.Binary
        check((condition.left as SqlExpr.Column).columnName == "entry_key")
        val group = query.groupBy!!.items.single() as SqlGroupingItem.Expr
        check((group.item as SqlExpr.Column).columnName == "entry_key")
        check(query.orderBy.single().ordering == SqlOrdering.Asc)
        check(task.parsed().jdbcParamList.toList() == listOf(11 + index))
    }
}

fun box(): String {
    verifyClauses()
    val task = Dynamic.derived(42)
    val query = task.statement as SqlQuery.Select
    val source = query.from.single() as SqlTable.Subquery
    check((source.query as SqlQuery.Select).from.single() is SqlTable.Join)
    check(((query.where as SqlExpr.Binary).left as SqlExpr.Column).columnName == "detailRank")
    check((query.orderBy.single().expr as SqlExpr.Column).columnName == "detailRank")
    // The inner JOIN binds the example row before the outer WHERE binds the derived alias.
    val values = task.parsed().jdbcParamList.toList()
    check(values == listOf(31, 42)) { "Unexpected derived bind order: $values" }
    return "OK"
}
