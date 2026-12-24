/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.Table
import com.kotlinorm.compiler.support.CompilerTestDataSourceWrapper
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import kotlin.reflect.KType
import kotlin.reflect.typeOf

@Table("projects")
data class Project(var id: Int = 0, var title: String? = null, var ignored: Long = 0L) : KPojo

private var constructorCalls = 0

data class Card(val key: Int, val label: String?, val suffix: String = "!") {
    init { constructorCalls++ }
}

/** Fail if the compiler creates a DTO at plan time, or maps by label rather than ordinal. */
private object Reader : KronosRowMappingDataSourceWrapper, KronosDataSourceWrapper by CompilerTestDataSourceWrapper {
    var queries = 0
    var empty = false

    /** Reverse named arguments in the source must preserve the SQL and reader order together. */
    private fun row(task: KAtomicQueryTask): KronosRow {
        val query = task.statement as SqlQuery.Select
        check(query.select.size == 2 && query.where != null) { task.sql }
        check(task.sql.indexOf("title") < task.sql.indexOf("id")) { task.sql }
        check("ignored" !in task.sql)
        queries++
        return object : KronosRow() {
            override val rowNumber = 0

            override fun get(position: Int, targetType: KType): Any? = when (position) {
                1 -> null.also { check(targetType == typeOf<String?>()) }
                2 -> 9.also { check(targetType == typeOf<Int>()) }
                else -> error("Unexpected column $position")
            }

            override fun get(label: String, targetType: KType): Any? = error(label)
        }
    }

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> =
        listOf(mapper(row(task)))

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> =
        if (empty) KronosRowFirstResult.Empty else KronosRowFirstResult.Present(mapper(row(task)))
}

/**
 * Compile the same source with both FIR parsers. The DTO has no default constructor
 * or entity metadata. No expected result type is available when resolving select.
 */
fun box(): String {
    Kronos.dataSource = { Reader }
    val query = Project().select { Card(label = it.title, key = it.id) }.where { it.id == 9 }
    check(constructorCalls == 0)
    val cards = query.toList()
    val card: Card = cards.single()
    check(card.key == 9 && card.label == null && card.suffix == "!")
    check(constructorCalls == 1 && Reader.queries == 1)

    // A second execution builds a fresh result. No row means no constructor call.
    val first = Project().select { Card(label = it.title, key = it.id) }.where { it.id == 9 }.first()
    check(first == card && first !== card)
    Reader.empty = true
    check(query.firstOrNull() == null && constructorCalls == 2)
    Reader.empty = false
    verifyOuterJoinArgument()
    verifyLiteralArguments()
    return "OK"
}

@Table("translations")
data class Translation(val project: Int = 0, val title: String = "") : KPojo

data class Localized<T>(val title: T, val key: Int)

/**
 * The right-hand title is non-null in Kotlin but nullable after a left join. The
 * generic DTO accepts the extended type. Reader checks that the generated mapper
 * requests String? at position one and leaves the required root key as Int.
 */
private fun verifyOuterJoinArgument() {
    val query = Project().join(Translation()) { project, translation ->
        leftJoin { project.id == translation.project }
            .select { Localized<String?>(translation.title, project.id) }
            .where { project.id == 9 }
    }
    val row: Localized<String?> = query.toList(Reader).single()
    check(row == Localized<String?>(null, 9))
    check(Reader.queries == 3)
}

/**
 * A bare null uses the declared parameter type. The SQL-looking text is a value
 * in a constructor, even though a standalone selector can accept a raw SQL string.
 */
private fun verifyLiteralArguments() {
    val query = Project().select { Card(it.id, null, "CURRENT_TIMESTAMP") }
    val statement = query.toSqlQuery(Reader) as SqlQuery.Select
    val items = statement.select.map { it as SqlSelectItem.Expr }
    check(items.map { it.alias }.distinct().size == 3)
    check((items[0].expr as SqlExpr.Column).columnName == "id")
    check(items[1].expr == SqlExpr.NullLiteral)
    check(items[2].expr == SqlExpr.StringLiteral("CURRENT_TIMESTAMP"))
    check(constructorCalls == 2)
}
