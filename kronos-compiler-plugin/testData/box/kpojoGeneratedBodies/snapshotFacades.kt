// FILE: entity.kt
import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo

@Table("facade_entry")
class FacadeEntry(@Column("entry_id") var id: Int = 0) : KPojo

// FILE: plain.kt
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.orm.select.select

fun plainQuery(key: Int) =
    FacadeEntry().select().where { it.id == key }.build(CompilerTestDataSourceWrapper).atomicTask

// FILE: custom.kt
@file:kotlin.jvm.JvmName("CustomQueries")

import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.orm.select.select

fun customQuery(key: Int) =
    FacadeEntry().select().where { it.id == key }.build(CompilerTestDataSourceWrapper).atomicTask

// FILE: shared.kt
@file:kotlin.jvm.JvmName("SharedQueries")
@file:kotlin.jvm.JvmMultifileClass

import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.orm.select.select

fun sharedQuery(key: Int) =
    FacadeEntry().select().where { it.id == key }.build(CompilerTestDataSourceWrapper).atomicTask

// FILE: with-dash.kt
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.orm.select.select

fun dashedQuery(key: Int) =
    FacadeEntry().select().where { it.id == key }.build(CompilerTestDataSourceWrapper).atomicTask

// FILE: box.kt
import com.kotlinorm.syntax.statement.SqlQuery

/** Only a plain source name without a custom or shared facade can own the fallback holder. */
private fun hasSqlHolder(file: String): Boolean {
    val loader = FacadeEntry::class.java.classLoader
    return try {
        Class.forName("\$KronosSql\$File\$$file", false, loader)
        true
    } catch (_: ClassNotFoundException) {
        false
    }
}

/**
 * Compare the compiled normal path with three reasons to keep the original
 * recorder. Running each twice checks that even a reused tree gets fresh binds.
 */
fun box(): String {
    val standard = plainQuery(21)
    val later = plainQuery(22)
    check((standard.statement as SqlQuery.Select).where === (later.statement as SqlQuery.Select).where)
    for (query in listOf(::plainQuery, ::customQuery, ::sharedQuery, ::dashedQuery)) {
        for (key in listOf(21, 22)) {
            val parsed = query(key).parsed()
            check(parsed.jdbcSql == standard.parsed().jdbcSql)
            check(parsed.jdbcParamList.toList() == listOf(key))
        }
    }
    check(hasSqlHolder("plain"))
    check(!hasSqlHolder("custom"))
    check(!hasSqlHolder("shared"))
    check(!hasSqlHolder("with-dash"))
    return "OK"
}
