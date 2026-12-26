/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.max
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import java.lang.reflect.Modifier

@Table("grouped_sale")
data class GroupedSale(
    @Column("source_region") var region: Int = 0,
    @Column("gross_amount") var amount: Int = 0
) : KPojo

data class RegionCount(val region: Int, val total: Long)
data class RangeSummary(val region: Int, val highest: Int?, val total: Long?)
data class Labelled(val region: Int, val title: String)

private val db = CompilerTestDataSourceWrapper

private fun countByRegion(row: GroupedSale) =
    row.select { RegionCount(it.region, count() as Long) }.groupBy { it.region }.toSqlQuery(db) as SqlQuery.Select

private fun summary(row: GroupedSale) =
    row.select { RangeSummary(it.region, max(it.amount), count()) }.groupBy { it.region }.toSqlQuery(db) as SqlQuery.Select

/** Verify the holder contains complete immutable projections, not just separately cached columns. */
private fun checkArguments() {
    val type = GroupedSale::class.java
    val holder = Class.forName(type.name.removeSuffix(type.simpleName) + "\$KronosSql\$GroupedSale", true, type.classLoader)
    val fields = holder.declaredFields.filter { it.type == List::class.java }
    check(fields.size == 2)
    for (field in fields) {
        check(Modifier.isFinal(field.modifiers) && Modifier.isStatic(field.modifiers) && Modifier.isPrivate(field.modifiers))
        field.isAccessible = true
        val items = field.get(null) as List<*>
        check(items === field.get(null))
        val properties = items.map { (it as Pair<*, *>).first }
        check(properties == if (items.size == 2) listOf("region", "") else listOf("region", "amount", ""))
    }
}

/** Runtime naming changes must reach projection, GROUP BY and aggregate operands independently. */
private fun verify(query: SqlQuery.Select, key: String, amount: String?) {
    val items = query.select.map { it as SqlSelectItem.Expr }
    check(items.size == if (amount == null) 2 else 3)
    check(items.map { it.alias } == items.indices.map { "__kronos_arg_" + (it + 1) })
    check(items.all { it.metadata?.expression === it.expr })
    val group = query.groupBy!!.items.single() as SqlGroupingItem.Expr
    check(group.item == SqlExpr.Column(columnName = key) && group.item == items.first().expr)
    if (amount != null) {
        val highest = items[1].expr as SqlExpr.Function
        check(highest.builtinFunction == SqlBuiltinFunction.Maximum)
        check(highest.args.single() == SqlExpr.Column(columnName = amount))
    }
    val total = items.last().expr as SqlExpr.Function
    check(total.builtinFunction == SqlBuiltinFunction.Count && total.args.isEmpty())
}

/** Retain old queries while a second execution changes the source. Literal arguments stay dynamic. */
fun box(): String {
    checkArguments()
    val row = GroupedSale()
    val count = countByRegion(row)
    val first = summary(row)
    val region = row.__columns.single { it.name == "region" }
    val amount = row.__columns.single { it.name == "amount" }
    try {
        region.columnName = "tenant_region"
        amount.columnName = "tenant_amount"
        verify(summary(row), "tenant_region", "tenant_amount")
        verify(countByRegion(row), "tenant_region", null)
        verify(first, "source_region", "gross_amount")
        verify(count, "source_region", null)
    } finally {
        region.columnName = "source_region"
        amount.columnName = "gross_amount"
    }
    verify(summary(row), "source_region", "gross_amount")
    val label = row.select { Labelled(it.region, "literal") }.toSqlQuery(db) as SqlQuery.Select
    check((label.select[1] as SqlSelectItem.Expr).expr == SqlExpr.StringLiteral("literal"))
    return "OK"
}
