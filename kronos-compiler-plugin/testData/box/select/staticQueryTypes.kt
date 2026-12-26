/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.select.select
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.utils.KPojoConstructionPlan
import com.kotlinorm.utils.KPojoFactory
import com.kotlinorm.utils.StaticTypeInfo
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

@Table("token_source")
data class TokenRow(var id: Int = 0, var label: String = "") : KPojo

data class TokenCard(val id: Int)

private val observed = mutableListOf<KAtomicQueryTask>()
private val db = object : KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    override fun toList(task: KAtomicQueryTask): List<Any?> {
        observed.add(task)
        return listOf("text")
    }
    override fun first(task: KAtomicQueryTask): Any? {
        observed.add(task)
        return if (task.targetType.isMarkedNullable) null else 7L
    }
}

private fun labels() = TokenRow().select { it.label }.cascade(false).toList<String>(db)
private fun total() = TokenRow().select { count().alias("total") }.cascade(false).first<Long>(db)
private fun optional() = TokenRow().select().cascade(false).firstOrNull<Long>(db)
private fun card() = TokenRow().select { TokenCard(it.id) }.build(db).atomicTask.targetType

private fun constants(): List<Any> {
    val anchor = TokenRow::class.java
    val owner = Class.forName(anchor.name.removeSuffix(anchor.simpleName) + "\$KronosTypes\$TokenRow", true, anchor.classLoader)
    return owner.declaredFields.filter { it.name.startsWith("site") }.map {
        check(Modifier.isPrivate(it.modifiers) && Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers))
        it.isAccessible = true
        it.get(null)
    }
}

/** The factory remains between receiver evaluation and the terminal's wrapper expression. */
private fun checkContextOrder(contexts: List<KType>) {
    val events = mutableListOf<String>()
    fun source() = TokenRow().also { events += "source" }
    fun wrapper() = db.also { events += "wrapper" }
    fun ordering(): String {
        val query = source().select { it.label }.orderBy { it.id }.toSqlQuery(wrapper()) as SqlQuery.Select
        return (query.orderBy.single().expr as SqlExpr.Column).columnName
    }

    val registrations = contexts.map { type ->
        // Obtain fresh instances before registering the override, avoiding recursive lookup.
        val rows = List(2) { Kronos.createKPojo(type) }
        check(rows[0] !== rows[1] && rows[0].__columns !== rows[1].__columns)
        var index = 0
        Kronos.registerKPojoFactory(type, KPojoFactory { requested ->
            check(requested === type)
            events += "factory"
            val row = rows[index]
            row.__columns.first { it.name == "id" }.columnName = "ordered_$index"
            index++
            row
        })
    }
    try {
        check(ordering() == "ordered_0")
        check(ordering() == "ordered_1")
        check(events == listOf("source", "factory", "wrapper", "source", "factory", "wrapper"))
    } finally {
        registrations.forEach { it.close() }
    }
    check(ordering() == "id")
}

fun box(): String {
    val fields = constants()
    val tokens = fields.filterIsInstance<KType>()
    check(tokens.toSet().size == tokens.size)
    for (type in listOf(typeOf<KPojo>(), typeOf<KPojo?>(), typeOf<TokenCard>(), typeOf<TokenRow>(), typeOf<TokenRow?>())) {
        check(type in tokens) { "No token for $type in $tokens" }
    }
    check(tokens.single { it == typeOf<TokenCard>() } === card())
    repeat(2) {
        check(labels() == listOf("text"))
        check(total() == 7L)
        check(optional() == null)
    }
    val expected = listOf(typeOf<String>(), typeOf<Long>(), typeOf<Long?>())
    observed.forEachIndexed { index, task ->
        check(tokens.single { it == expected[index % 3] } === task.targetType)
        check(fields.any { it is StaticTypeInfo && it === task.targetTypeInfo })
    }

    // An override installed after the first successful SELECT must take effect on
    // the next invocation. Closing it must restore the generated factory.
    var attempts = 0
    val contexts = tokens.filter { (it.classifier as? KClass<*>)?.simpleName?.startsWith("KronosSelectContext_") == true }
    check(contexts.isNotEmpty())
    check(fields.filterIsInstance<KPojoConstructionPlan>().size == contexts.size)
    checkContextOrder(contexts)
    val handles = contexts.map { type ->
        Kronos.registerKPojoFactory(type, KPojoFactory { requested ->
            check(requested === type)
            attempts++
            error("observe factory")
        })
    }
    try {
        repeat(2) {
            check(runCatching { labels() }.isFailure)
            check(runCatching { total() }.isFailure)
        }
        check(attempts == 4)
    } finally {
        handles.forEach { it.close() }
    }
    check(labels() == listOf("text"))
    check(total() == 7L)
    var effects = ""
    fun source() = db.also { effects += "wrapper" }
    fun custom(): StaticTypeInfo? {
        effects += "-info"
        return null
    }
    TokenRow().select().cascade(false).toList<String>(source(), custom())
    check(effects == "wrapper-info")
    return "OK"
}
