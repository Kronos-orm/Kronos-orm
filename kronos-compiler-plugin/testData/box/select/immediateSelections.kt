/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem

@Table("snapshot_rows")
data class SnapshotRow(var id: Int = 0, var rank: Int = 0) : KPojo

data class WideRow(
    var id: Int = 0, var rank: Int = 0, var a: String = "", var b: String? = null, var enabled: Boolean = false
) : KPojo

data class SnapshotDto(val id: Int)

private val calls = mutableListOf<String>()
private lateinit var observed: KAtomicQueryTask
private object Database : KronosRowMappingDataSourceWrapper, KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    override fun toList(task: KAtomicQueryTask): List<Any?> {
        calls += "list"
        observed = task
        return listOf(42)
    }

    override fun first(task: KAtomicQueryTask): Any? {
        calls += "first"
        observed = task
        return 7L
    }

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> = error("unexpected mapper")

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> {
        calls += "dto"
        observed = task
        return KronosRowFirstResult.Empty
    }
}

// Each positive case has its own class file so one optimized site cannot hide a miss elsewhere.
private object DirectScalar {
    fun read(row: WideRow, from: Int, end: Int) = row.select { it.rank }
        .where { it.id >= from && it.id < end }.orderBy { it.id }.cascade(false).toList<Int>(Database)
}

private object DirectAggregate {
    fun read(row: SnapshotRow, key: Int) = row.select { count().alias("total") }
        .where { it.id == key }.cascade(false).first<Long>(Database)
}

private object DirectDto {
    fun read(row: SnapshotRow, key: Int) = row.select { SnapshotDto(it.id) }
        .where { it.id == key }.firstOrNull(Database)
}

class RoutedRow(var id: Int = 0, var reject: Boolean = false) : KPojo {
    override var __tableName: String
        get() {
            if (reject) {
                calls += "route"
                error("route failure")
            }
            return "routed"
        }
        set(_) = Unit
}

// Omitting the value export must leave live metadata and wrapper evaluation in order.
private object DirectWhole {
    fun read(row: RoutedRow) = row.select().cascade(false).toList<Int>(Database.also { calls += "wrapper" })
}

class ManualRow(var id: Int = 2) : KPojo {
    override fun toDataMap(): MutableMap<String, Any?> {
        calls += "export"
        if (id < 0) error("export failure")
        id++
        return mutableMapOf("id" to id)
    }
}

class VolatileRow(@Volatile var id: Int = 1, var rank: Int = 2) : KPojo

open class ExtensibleRow(var id: Int = 3, var rank: Int = 4) : KPojo

class CustomRow : ExtensibleRow() {
    override fun toDataMap(): MutableMap<String, Any?> {
        calls += "virtual"
        return mutableMapOf("id" to id, "rank" to rank)
    }
}

private object Retained {
    fun manual(row: ManualRow) = row.select { it.id }.cascade(false).toList<Int>(
        Database.also { calls += "wrapper" }
    )

    fun virtual(row: ExtensibleRow) = row.select { count().alias("total") }.cascade(false).first<Long>(Database)
    fun volatile(row: VolatileRow) = row.select { it.rank }.cascade(false).toList<Int>(Database)
    fun task(row: SnapshotRow) = row.select { SnapshotDto(it.id) }.build(Database)
    fun dto(row: ManualRow) = row.select { SnapshotDto(it.id) }.firstOrNull(Database)
    fun by(row: SnapshotRow) = row.select { it.rank }.by { it.id }.cascade(false).toList<Int>(Database)
    fun patched(row: SnapshotRow) = row.select { it.rank }.patch("id" to 22).where().cascade(false).toList<Int>(Database)
    fun membership(row: SnapshotRow, ids: List<Int>) =
        row.select { it.rank }.where { it.id in ids }.cascade(false).toList<Int>(Database)

    fun escaped(row: SnapshotRow): List<Int> {
        val query = row.select { it.rank }.cascade(false)
        row.id = 99
        return query.where().toList<Int>(Database)
    }

    fun mutable(row: SnapshotRow) = row.select { it.rank }.also { row.id++ }
        .where().cascade(false).toList<Int>(Database)

    private fun rhs(row: SnapshotRow): Int {
        calls += "rhs"
        if (row.id < 0) error("rhs failure")
        return ++row.id
    }

    fun dynamic(row: SnapshotRow) = row.select { it.rank }.where { it.id == rhs(row) }
        .cascade(false).toList<Int>(Database.also { calls += "wrapper" })
}

/** The token is private to generated code. Inspect JVM linkage without using any internal Core API. */
private fun checkLinkage(owner: Class<*>, expected: Boolean) {
    val name = owner.name.replace('.', '/') + ".class"
    val bytes = checkNotNull(owner.classLoader.getResourceAsStream(name)).use { it.readBytes() }
    val linked = "com/kotlinorm/orm/select/ImmediateSelection" in bytes.toString(Charsets.ISO_8859_1)
    check(linked == expected) { "Unexpected snapshot policy in $name" }
}

fun box(): String {
    checkLinkage(DirectScalar::class.java, true)
    checkLinkage(DirectAggregate::class.java, true)
    checkLinkage(DirectDto::class.java, true)
    checkLinkage(DirectWhole::class.java, true)
    checkLinkage(Retained::class.java, false)

    val wide = WideRow()
    val column = wide.__columns.single { it.name == "rank" }
    val original = column.columnName
    try {
        repeat(2) { i ->
            column.columnName = "custom_$i"
            check(DirectScalar.read(wide, i, i + 3) == listOf(42))
            check(observed.parsed().jdbcParamList.toList() == listOf(i, i + 3))
            val item = (observed.statement as SqlQuery.Select).select.single() as SqlSelectItem.Expr
            check((item.expr as SqlExpr.Column).columnName == column.columnName)
            check(item.metadata?.outputName == "rank")
        }
    } finally {
        column.columnName = original
    }
    check(DirectAggregate.read(SnapshotRow(), 11) == 7L)
    check(observed.parsed().jdbcParamList.toList() == listOf(11))
    check(DirectDto.read(SnapshotRow(), 12) == null)
    check(observed.parsed().jdbcParamList.toList() == listOf(12))
    check(calls == listOf("list", "list", "first", "dto"))

    calls.clear()
    val routed = RoutedRow()
    routed.reject = true
    check(runCatching { DirectWhole.read(routed) }.exceptionOrNull()?.message == "route failure")
    check(calls == listOf("route"))

    calls.clear()
    val manual = ManualRow()
    Retained.manual(manual)
    check(manual.id == 3)
    Retained.dto(manual)
    Retained.virtual(CustomRow())
    check(calls == listOf("export", "wrapper", "list", "export", "dto", "virtual", "first"))
    calls.clear()
    check(runCatching { Retained.manual(ManualRow(-1)) }.exceptionOrNull()?.message == "export failure")
    check(calls == listOf("export"))

    calls.clear()
    Retained.dynamic(SnapshotRow(14))
    check(observed.parsed().jdbcParamList.toList() == listOf(15))
    check(calls == listOf("rhs", "wrapper", "list"))
    calls.clear()
    check(runCatching { Retained.dynamic(SnapshotRow(-1)) }.exceptionOrNull()?.message == "rhs failure")
    check(calls == listOf("rhs"))

    Retained.escaped(SnapshotRow(16))
    check(observed.paramMap["id"] == 16)
    Retained.mutable(SnapshotRow(17))
    check(observed.paramMap["id"] == 17)
    Retained.by(SnapshotRow(18))
    check(observed.paramMap["id"] == 18)
    Retained.patched(SnapshotRow(19))
    check(observed.paramMap["id"] == 22)
    Retained.membership(SnapshotRow(), emptyList())
    check(observed.paramMap.isEmpty())
    return "OK"
}
