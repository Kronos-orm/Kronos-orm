/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

// Verifies projection-local firstOrNull/find calls stay scalar SQL subqueries and expose nullable types.

import com.kotlinorm.annotations.Table
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.find
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.table.SqlTable

@Table("tb_scalar_terminal_order")
data class ScalarTerminalOrder(
    var id: Int? = null,
    var userId: Int? = null,
) : KPojo

@Table("tb_scalar_terminal_user")
data class ScalarTerminalUser(
    var id: Int? = null,
    var name: String = "",
) : KPojo

/**
 * Building either projection must succeed without a data source. Only inspect SQL
 * here so an accidental eager terminal fails before any result mapping occurs.
 */
fun box(): String {
    verifyKotlinTerminals()
    verifyAggregateRowBounds()
    val firstOrNullQuery = ScalarTerminalOrder().select { order ->
        [
            order.id,
            ScalarTerminalUser()
                .select { user -> user.name }
                .where { user -> user.id == order.userId }
                .firstOrNull() to "username"
        ]
    }
    val findQuery = ScalarTerminalOrder().select { order ->
        [
            order.id,
            ScalarTerminalUser()
                .select { user -> user.name }
                .where { user -> user.id == order.userId }
                .find { user -> user.name == "Ada" } to "username"
        ]
    }

    requireNullableString { firstOrNullQuery.first().username }
    requireNullableString { findQuery.first().username }
    val firstOrNullSql = firstOrNullQuery.toSqlQuery() as SqlQuery.Select
    val findSql = findQuery.toSqlQuery() as SqlQuery.Select
    val firstOrNullItem = firstOrNullSql.select.filterIsInstance<SqlSelectItem.Expr>()
        .singleOrNull { it.metadata?.outputName == "username" }
    val findItem = findSql.select.filterIsInstance<SqlSelectItem.Expr>()
        .singleOrNull { it.metadata?.outputName == "username" }

    // An extra FROM (SELECT ...) hides the outer order from the correlated predicate on H2.
    for ((name, item) in listOf("firstOrNull" to firstOrNullItem, "find" to findItem)) {
        val query = (item?.expr as? SqlExpr.Subquery)?.query as? SqlQuery.Select
            ?: return "$name did not become a scalar select"
        if (query.from.singleOrNull() is SqlTable.Subquery) return "$name introduced a derived table"
        if (query.where == null) return "$name lost its correlated predicate"
        if ((query.limit?.fetch?.limit as? SqlExpr.NumberLiteral)?.number != "1") return "$name lost its row bound"
    }
    return "OK"
}

private fun requireNullableString(@Suppress("UNUSED_PARAMETER") expression: () -> String?) = Unit

/** Same spellings as the query API, with ordinary user-defined behavior. */
private class LocalNames(private val names: List<String>) {
    fun first(): String = names.last()
    fun firstOrNull(): String? = names.lastOrNull()
    fun find(match: (String) -> Boolean): String? = names.lastOrNull(match)
    fun take(size: Int): List<String> = names.takeLast(size)
}

/**
 * Calls inside the projection still use the receiver's Kotlin overloads when
 * the receiver is a collection or an unrelated class. Check their actual values
 * and ensure that only the explicitly selected id becomes a SQL column.
 */
private fun verifyKotlinTerminals() {
    val names = listOf("Ada", "Amy")
    val local = LocalNames(names)
    var evaluated = false
    val query = ScalarTerminalOrder().select { order ->
        // The opposite order makes accidental dispatch to the standard overload observable.
        check(names.first() == "Ada" && names.firstOrNull() == "Ada")
        check(names.take(1).find { it.startsWith("A") } == "Ada")
        check(local.first() == "Amy" && local.firstOrNull() == "Amy")
        check(local.find { it.startsWith("A") } == "Amy" && local.take(1) == listOf("Amy"))
        evaluated = true
        order.id
    }
    val select = query.toSqlQuery() as SqlQuery.Select
    check(evaluated)
    check((select.select.single() as SqlSelectItem.Expr).expr is SqlExpr.Column)
}

/**
 * An ordinary aggregate has one row without TAKE. Grouping and windowing remove
 * that guarantee, so those two scalar operands keep their explicit one-row bounds.
 */
private fun verifyAggregateRowBounds() {
    val outer = ScalarTerminalOrder().select {
        [
            ScalarTerminalUser().select { count().alias("total") }.alias("allUsers"),
            ScalarTerminalUser().select { count().alias("total") }
                .groupBy { it.name }.take(1).alias("oneGroup"),
            ScalarTerminalUser().select { count().over { }.alias("total") }
                .take(1).alias("oneWindow")
        ]
    }.toSqlQuery() as SqlQuery.Select
    val items = outer.select.map { it as SqlSelectItem.Expr }
    check(items.map { it.metadata?.outputName } == listOf("allUsers", "oneGroup", "oneWindow"))
    val subqueries = items.map { (it.expr as SqlExpr.Subquery).query as SqlQuery.Select }
    check(subqueries.first().limit == null)
    check(subqueries[1].groupBy?.items?.size == 1)
    val window = (subqueries[2].select.single() as SqlSelectItem.Expr).expr as SqlExpr.Window
    check(window.window.partitionBy.isEmpty())
    check(window.window.orderBy.isEmpty())
    check(subqueries.drop(1).all { it.limit?.fetch?.limit == SqlExpr.NumberLiteral("1") })
}
