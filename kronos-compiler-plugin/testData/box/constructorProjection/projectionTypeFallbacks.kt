/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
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
import kotlin.reflect.KType
import kotlin.reflect.typeOf

@Table("invoice_source")
data class InvoiceSource(
    @Column("invoice_key") var key: Int = 0,
    @Column("external-note") var note: String? = null
) : KPojo

data class WrappedKey<T>(val value: T)
data class PublicPair(val first: Int, val second: Int)
data class MixedPair(val key: Int, val note: String?)
data class TypedPair<T>(val key: Int, val note: T)
private data class PrivatePair(val key: Int, val note: String?)
object Results {
    data class NestedPair(val key: Int, val note: String?)
}

/** Enforce the mapper contract independently from the values supplied by the query builder. */
private object InvoiceReader : KronosRowMappingDataSourceWrapper,
    KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    val types = mutableListOf<KType>()

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> {
        check(task.targetType == typeOf<WrappedKey<Int>>())
        val query = task.statement as SqlQuery.Select
        check((query.select.single() as SqlSelectItem.Expr).expr == SqlExpr.Column(columnName = "invoice_key"))
        return KronosRowFirstResult.Present(mapper(InvoiceRow(null)))
    }

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> {
        types += task.targetType
        val query = task.statement as SqlQuery.Select
        val items = query.select.map { it as SqlSelectItem.Expr }
        check(items.map { it.alias } == listOf("__kronos_arg_1", "__kronos_arg_2"))
        check(items.map { (it.expr as SqlExpr.Column).columnName } == listOf("invoice_key", "external-note"))
        return listOf(mapper(InvoiceRow(null)), mapper(InvoiceRow("paid")))
    }
}

private class InvoiceRow(private val note: String?) : KronosRow() {
    override val rowNumber = 0
    override fun get(position: Int, targetType: KType): Any? = when (position) {
        1 -> 41.also { check(targetType == typeOf<Int>()) }
        2 -> note.also { check(targetType == typeOf<String?>()) }
        else -> error("Unexpected position $position")
    }
    override fun get(label: String, targetType: KType): Nothing = error("Unexpected named read $label")
}

/**
 * A pair can be published only as a whole. A non-identifier physical name in the second
 * position forces the ordinary collector, even when the first position could be frozen.
 */
private fun checkPhysicalNames(source: InvoiceSource) {
    val query = source.select { PublicPair(it.key, it.key) }
    val columns = (query.toSqlQuery(InvoiceReader) as SqlQuery.Select).select.map { it as SqlSelectItem.Expr }
    check(columns.map { it.alias } == listOf("__kronos_arg_1", "__kronos_arg_2"))
    check(columns.map { it.expr } == List(2) { SqlExpr.Column(columnName = "invoice_key") })
    check(query.build(InvoiceReader).atomicTask.targetType == typeOf<PublicPair>())
    check(source.select { MixedPair(it.key, it.note) }.toList(InvoiceReader) ==
        listOf(MixedPair(41, null), MixedPair(41, "paid")))

    // A retained query keeps its own column snapshots across an unrelated execution.
    val field = source.__columns.single { it.name == "key" }
    val previous = field.columnName
    try {
        field.columnName = "tenant_key"
        val rebound = source.select { PublicPair(it.key, it.key) }.toSqlQuery(InvoiceReader) as SqlQuery.Select
        check(rebound.select.map { (it as SqlSelectItem.Expr).expr } == List(2) { SqlExpr.Column(columnName = "tenant_key") })
        check(columns.all { it.expr == SqlExpr.Column(columnName = "invoice_key") })
    } finally {
        field.columnName = previous
    }
}

/** Generic arguments, nested ownership and file visibility must survive the ordinary inline path. */
private fun checkTypeArguments(source: InvoiceSource) {
    check(source.select { WrappedKey<Int>(it.key) }.first(InvoiceReader) == WrappedKey(41))
    val typed: List<TypedPair<String?>> = source.select { TypedPair<String?>(it.key, it.note) }.toList(InvoiceReader)
    val nested = source.select { Results.NestedPair(it.key, it.note) }.toList(InvoiceReader)
    val hidden = source.select { PrivatePair(it.key, it.note) }.toList(InvoiceReader)
    check(typed == listOf(TypedPair<String?>(41, null), TypedPair<String?>(41, "paid")))
    check(nested == listOf(Results.NestedPair(41, null), Results.NestedPair(41, "paid")))
    check(hidden == listOf(PrivatePair(41, null), PrivatePair(41, "paid")))
    check(InvoiceReader.types == listOf(
        typeOf<MixedPair>(), typeOf<TypedPair<String?>>(), typeOf<Results.NestedPair>(), typeOf<PrivatePair>()
    ))
}

/** Only closed top-level result types may be published by the file's static type holder. */
private fun checkSharedTypes() {
    val owner = InvoiceSource::class.java
    val holder = Class.forName(owner.name.removeSuffix(owner.simpleName) + "\$KronosTypes\$InvoiceSource", true, owner.classLoader)
    val tokens = holder.declaredFields.filter { it.type == KType::class.java }.map {
        it.isAccessible = true
        it.get(null) as KType
    }
    check(typeOf<PublicPair>() in tokens && typeOf<MixedPair>() in tokens)
    check(typeOf<WrappedKey<Int>>() !in tokens)
    check(typeOf<TypedPair<String?>>() !in tokens)
    check(typeOf<Results.NestedPair>() !in tokens)
    check(typeOf<PrivatePair>() !in tokens)
}

fun box(): String {
    val source = InvoiceSource()
    checkPhysicalNames(source)
    checkTypeArguments(source)
    checkSharedTypes()
    return "OK"
}
