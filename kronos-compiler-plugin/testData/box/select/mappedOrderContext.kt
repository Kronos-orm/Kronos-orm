/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.NamingStrategy
import com.kotlinorm.orm.select.SelectClause
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.utils.KPojoFactory
import kotlin.reflect.typeOf

object CustomColumn : NamingStrategy {
    var calls = 0
    override fun k2db(name: String): String {
        calls++
        return "dynamic_" + name
    }
    override fun db2k(name: String) = name.removePrefix("dynamic_")
}

@Table("sections", naming = Naming.LINE_HUMP)
data class MappedSection(
    @Column("id") var indexNo: Int = 0,
    @Column("parent_id") var ownerNo: Int = 0,
    @Column("name") var titleText: String? = null,
    var sortRank: Int = 0,
    @Column(naming = Naming.NONE) var exactKey: Int = 0,
    @Column(namingWith = CustomColumn::class) var tenantCode: String = ""
) : KPojo

private lateinit var captured: KAtomicQueryTask
private val db = object : KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    override fun toList(task: KAtomicQueryTask): List<Any?> {
        captured = task
        return listOf("ok")
    }
}

private inline fun <reified C : KPojo> SelectClause<*, *, C>.contextType() = typeOf<C>()
private fun SqlQuery.orderColumn() = ((this as SqlQuery.Select).orderBy.single().expr as SqlExpr.Column).columnName

private fun execute(row: MappedSection, key: Int): String {
    val values = row.select { it.titleText }.where { it.ownerNo == key }
        .orderBy { it.indexNo }.cascade(false).toList<String?>(db)
    check(values == listOf("ok"))
    val query = captured.statement as SqlQuery.Select
    val item = query.select.single() as SqlSelectItem.Expr
    check((item.expr as SqlExpr.Column).columnName == "name" && item.metadata?.outputName == "titleText")
    check(((query.where as SqlExpr.Binary).left as SqlExpr.Column).columnName == "parent_id")
    check(captured.parsed().jdbcParamList.toList() == listOf(key))
    return query.orderColumn()
}

fun box(): String {
    val row = MappedSection()
    val type = row.select { it.titleText }.contextType()
    val count = CustomColumn.calls
    val context = Kronos.createKPojo(type)
    // Unselected properties resolve to physical columns. Do not call an arbitrary naming object twice.
    check(CustomColumn.calls == count)
    check(context.__columns.single { it.name == "indexNo" }.columnName == "id")
    check(context.__columns.single { it.name == "ownerNo" }.columnName == "parent_id")
    check(context.__columns.single { it.name == "sortRank" }.columnName == "sort_rank")
    check(context.__columns.single { it.name == "exactKey" }.columnName == "exactKey")
    check(context.__columns.single { it.name == "titleText" }.columnName == "titleText")
    check(execute(row, 7) == "id")

    // A live context factory owns its descriptors. The prebuilt syntax must yield to a rename.
    context.__columns.single { it.name == "indexNo" }.columnName = "routed_id"
    val registration = Kronos.registerKPojoFactory(type, KPojoFactory { context })
    try {
        check(execute(row, 8) == "routed_id")
    } finally {
        registration.close()
    }
    check(execute(row, 9) == "id")

    var visits = 0
    val dynamic = row.select { it.titleText }.orderByDesc { visits++; it.ownerNo }.toSqlQuery(db)
    check(visits == 1 && dynamic.orderColumn() == "parent_id")
    val alias = row.select { [it.titleText.alias("displayName")] }.orderBy { it.displayName }.toSqlQuery(db)
    check(alias.orderColumn() == "displayName")
    val upstream = row.select { [it.indexNo, it.titleText] }
    val derived = upstream.select { it.titleText }.orderBy { it.indexNo }.toSqlQuery(db)
    check(derived.orderColumn() == "indexNo")
    return "OK"
}
