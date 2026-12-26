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
import com.kotlinorm.syntax.statement.SqlQuery

@Table("members")
data class StaticMembershipRow(@Column("member_id") var id: Int? = null) : KPojo

data class MemberCard(val id: Int?)

private fun included(row: StaticMembershipRow, ids: List<Int?>) =
    row.select().where { it.id in ids }.build(CompilerTestDataSourceWrapper).atomicTask

private fun excluded(row: StaticMembershipRow, ids: Array<Int?>) =
    row.select { MemberCard(it.id) }.where { it.id !in ids }.build(CompilerTestDataSourceWrapper).atomicTask

/** The same two compiled sites must handle empty, nullable, repeated and changing inputs. */
private fun checkWidths(row: StaticMembershipRow) {
    val pending = included(row, listOf(7, null, 7))
    val empty = included(row, emptyList())
    val all = excluded(row, emptyArray())
    check((empty.statement as SqlQuery.Select).where == SqlExpr.BooleanLiteral(false))
    check((all.statement as SqlQuery.Select).where == SqlExpr.BooleanLiteral(true))
    check(empty.paramMap.isEmpty() && all.paramMap.isEmpty())

    // Delay binding until both sites have observed a zero-width input.
    val rest = excluded(row, arrayOf(3, 6))
    check(((rest.statement as SqlQuery.Select).where as SqlExpr.In).withNot)
    check(rest.parsed().jdbcParamList.toList() == listOf(3, 6))
    check(pending.paramMap["idList"] == listOf(7, null, 7))
    check(pending.parsed().jdbcParamList.toList() == listOf(7, null, 7))
}

/** A runtime table or column change must not mutate a constant needed by another request. */
private fun checkRouting() {
    val row = StaticMembershipRow()
    val field = row.__columns.single { it.name == "id" }
    val original = field.columnName
    try {
        row.__tableName = "tenant_members"
        field.columnName = "tenant_id"
        val task = included(row, listOf(10))
        val expression = (task.statement as SqlQuery.Select).where as SqlExpr.In
        check(expression.expr == SqlExpr.Column("tenant_members", "tenant_id"))
        check(task.paramMap["idList"] == listOf(10))
    } finally {
        field.columnName = original
    }
}

/** Repeated predicates keep separate hook-visible names. A computed source still runs once. */
private fun checkEvaluation(row: StaticMembershipRow) {
    val first = listOf<Int?>(1, 2)
    val second = listOf<Int?>(3)
    val clause = row.select()
    val same = clause.where { it.id in first }.where { it.id !in second }
    check(same === clause)
    val task = same.build(CompilerTestDataSourceWrapper).atomicTask
    check(task.paramMap == mapOf("idList" to first, "idList@1" to second))
    check(task.parsed().jdbcParamList.toList() == listOf(1, 2, 3))

    var calls = 0
    fun computed(): List<Int?> {
        calls++
        return first
    }
    val dynamic = row.select().where { it.id in computed() }.build(CompilerTestDataSourceWrapper)
    check(calls == 1 && dynamic.atomicTask.parsed().jdbcParamList.toList() == first)
}

/** The fixed reference may be lifted. Its iterator still runs inside field binding, exactly once. */
private fun checkOneShot(row: StaticMembershipRow) {
    var iterations = 0
    val ids: Iterable<Int?> = Iterable {
        check(++iterations == 1)
        listOf(7, null, 9).iterator()
    }
    val task = row.select().where { it.id in ids }.build(CompilerTestDataSourceWrapper).atomicTask
    check(iterations == 1 && task.paramMap["idList"] == listOf(7, null, 9))
    check(task.parsed().jdbcParamList.toList() == listOf(7, null, 9))
}

/** A larger Boolean tree keeps both nested branches and evaluates each dynamic input once. */
private fun checkMixedPredicates(row: StaticMembershipRow) {
    val seen = mutableListOf<Int>()
    fun next(value: Int): List<Int?> {
        seen.add(value)
        return listOf(value, value + 1)
    }
    val task = row.select().where {
        (it.id in next(1) && it.id == 3) || (it.id !in next(4) && it.id == 6)
    }.build(CompilerTestDataSourceWrapper).atomicTask
    check(seen == listOf(1, 4))
    check(task.parsed().jdbcParamList.toList() == listOf(1, 2, 3, 4, 5, 6))
}

fun box(): String {
    checkWidths(StaticMembershipRow())
    checkRouting()
    checkEvaluation(StaticMembershipRow())
    checkMixedPredicates(StaticMembershipRow())
    checkOneShot(StaticMembershipRow())
    // List, array, two stable locals and the one-shot Iterable each have their own site.
    val anchor = StaticMembershipRow::class.java
    val prefix = anchor.name.removeSuffix(anchor.simpleName)
    val holder = Class.forName(prefix + "\$KronosSql\$" + anchor.simpleName, false, anchor.classLoader)
    check(holder.declaredFields.count { it.type == SqlExpr.In::class.java } == 5)
    return "OK"
}
