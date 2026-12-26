/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.statement.SqlQuery

@Table("ledger_2026")
data class BoundaryRow(@Column("row_key") var id: Int = 0, var score: Int = 0) : KPojo

private val db = CompilerTestDataSourceWrapper

// Inline bodies retain the actual FIR recorder even when an ordinary call could be hoisted.
// The test extension inspects those bodies, then the box executes the original expressions.
private inline fun named(row: BoundaryRow, key: Int) =
    row.select().where { it.id == key }.build(db).atomicTask

private inline fun scalar(row: BoundaryRow, key: Int) =
    row.select().where { it.id >= key }.build(db).atomicTask

private inline fun pair(row: BoundaryRow, low: Int, high: Int) =
    row.select().where { it.id < low || it.score >= high }.build(db).atomicTask

private inline fun members(row: BoundaryRow, keys: List<Int>) =
    row.select().where { it.id !in keys }.build(db).atomicTask

private inline fun tree(row: BoundaryRow, low: Int, keys: List<Int>, high: Int) =
    row.select().where { (it.id > low && it.score in keys) || it.id == high }.build(db).atomicTask

private inline fun grouped(row: BoundaryRow) =
    row.select { it.id }.groupBy { it.id }.orderByDesc { it.id.asc() }.toSqlQuery(db) as SqlQuery.Select

fun box(): String {
    val row = BoundaryRow()
    check(named(row, 7).paramMap == mapOf("id" to 7))
    check(scalar(row, 9).parsed().jdbcParamList.toList() == listOf(9))
    check(pair(row, 3, 15).parsed().jdbcParamList.toList() == listOf(3, 15))
    val excluded = members(row, listOf(4, 6))
    check(((excluded.statement as SqlQuery.Select).where as SqlExpr.In).withNot)
    check(excluded.parsed().jdbcParamList.toList() == listOf(4, 6))
    check(tree(row, 2, listOf(7, 8), 12).parsed().jdbcParamList.toList() == listOf(2, 7, 8, 12))
    val query = grouped(row)
    val key = query.groupBy!!.items.single() as SqlGroupingItem.Expr
    check((key.item as SqlExpr.Column).columnName == "row_key")
    check(query.orderBy.single().ordering == SqlOrdering.Asc)
    return "OK"
}
