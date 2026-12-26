/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlQuery

@Table("logic_rows")
data class LogicRow(@Column("row_id") var id: Int = 0, var rank: Int = 0) : KPojo

data class LogicResult(val rank: Int)

private val db = CompilerTestDataSourceWrapper

private fun range(row: LogicRow, a: Int, b: Int, c: Int, d: Int, e: Int) =
    row.select().where {
        (it.id >= a && (it.rank < b || it.id > c)) || (it.rank >= d && it.id < e)
    }.build(db).atomicTask

private fun names(a: Int, b: Int, c: Int) =
    LogicRow().select { LogicResult(it.rank) }.where {
        (it.id == a || it.id == b) && it.rank != c
    }.build(db).atomicTask

private fun membership(ids: List<Int>, minimum: Int, skipped: List<Int>) =
    LogicRow().select().where {
        (it.id in ids || it.rank > minimum) && it.id !in skipped
    }.build(db).atomicTask

private fun roots(): List<SqlExpr.Binary> {
    val anchor = LogicRow::class.java
    val prefix = anchor.name.removeSuffix(anchor.simpleName)
    val holder = Class.forName(prefix + "\$KronosSql\$" + anchor.simpleName, true, anchor.classLoader)
    return holder.declaredFields.filter { it.type == SqlExpr.Binary::class.java }.map {
        it.isAccessible = true
        it.get(null) as SqlExpr.Binary
    }
}

private fun SqlExpr.binary(op: SqlBinaryOperator): SqlExpr.Binary {
    val result = this as SqlExpr.Binary
    check(result.operator == op)
    return result
}

/** A later call must not alter an earlier task whose parameters have not yet been rendered. */
private fun checkRange(nodes: List<SqlExpr.Binary>) {
    val first = range(LogicRow(), 1, 2, 3, 4, 5)
    val second = range(LogicRow(), 6, 7, 8, 9, 10)
    val root = nodes.single { it.operator == SqlBinaryOperator.Or }
    check((first.statement as SqlQuery.Select).where === root)
    check((second.statement as SqlQuery.Select).where === root)
    val left = root.left.binary(SqlBinaryOperator.And)
    val middle = left.right.binary(SqlBinaryOperator.Or)
    val right = root.right.binary(SqlBinaryOperator.And)
    val leaves = listOf(left.left, middle.left, middle.right, right.left, right.right)
    val slots = leaves.map { ((it as SqlExpr.Binary).right as SqlExpr.Parameter).parameter as SqlParameter.SlotRef }
    check(slots.toSet().size == 5 && slots.all { it.slotId == 0 })
    check(first.parsed().jdbcParamList.toList() == listOf(1, 2, 3, 4, 5))
    check(second.parsed().jdbcParamList.toList() == listOf(6, 7, 8, 9, 10))

    val row = LogicRow()
    val field = row.__columns.first { it.name == "id" }
    val original = field.columnName
    try {
        field.columnName = "redirected_id"
        val changed = (range(row, 1, 2, 3, 4, 5).statement as SqlQuery.Select).where as SqlExpr.Binary
        val changedLeft = changed.left.binary(SqlBinaryOperator.And)
        check((changedLeft.left.binary(SqlBinaryOperator.GreaterThanEqual).left as SqlExpr.Column).columnName == "redirected_id")
        check((left.left.binary(SqlBinaryOperator.GreaterThanEqual).left as SqlExpr.Column).columnName == "row_id")
        check(changedLeft.right.binary(SqlBinaryOperator.Or).left === middle.left)
    } finally {
        field.columnName = original
    }
}

private fun checkNamedAndExpanded(nodes: List<SqlExpr.Binary>) {
    val named = names(3, 5, 7)
    check(named.paramMap == mapOf("id" to 3, "id@1" to 5, "rank" to 7))
    check(nodes.any { it === (named.statement as SqlQuery.Select).where })

    val dynamic = membership(listOf(10, 12), 11, listOf(15))
    val empty = membership(emptyList(), 20, listOf(21, 22))
    check(nodes.any { it.right is SqlExpr.In && (it.right as SqlExpr.In).withNot })
    check(dynamic.parsed().jdbcParamList.toList() == listOf(10, 12, 11, 15))
    check(empty.parsed().jdbcParamList.toList() == listOf(20, 21, 22))
    check(empty.paramMap["idList"] == listOf(21, 22) && "idList@1" !in empty.paramMap)
}

/** A throw short-circuits binding. A statement outside the operator tree must remain visible. */
private fun checkEvaluation(nodes: List<SqlExpr.Binary>) {
    val seen = mutableListOf<Int>()
    fun next(n: Int): Int {
        seen.add(n)
        if (n == 2) error("stop")
        return n
    }
    val failure = runCatching {
        LogicRow().select().where { it.id > next(1) && (it.rank < next(2) || it.id > next(3)) }
    }
    check(failure.exceptionOrNull()?.message == "stop" && seen == listOf(1, 2))

    fun mark() { seen.add(4) }
    val clause = LogicRow().select().where {
        mark()
        it.id == 1 && (it.rank == 2 || it.id == 3)
    }
    check(seen == listOf(1, 2, 4))
    check(clause.build(db).atomicTask.parsed().jdbcParamList.toList() == listOf(1, 2, 3))
    // The three successful sites and the throwing site each own a single root.
    check(nodes.size == 4)
}

fun box(): String {
    val nodes = roots()
    checkRange(nodes)
    checkNamedAndExpanded(nodes)
    checkEvaluation(nodes)
    return "OK"
}
