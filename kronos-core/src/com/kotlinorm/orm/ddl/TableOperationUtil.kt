/**
 * Copyright 2022-2025 kronos-orm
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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

package com.kotlinorm.orm.ddl

import com.kotlinorm.Kronos.logging
import com.kotlinorm.interfaces.infoIfEnabled
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.beans.logging.log
import com.kotlinorm.beans.task.KronosAtomicQueryTask
import com.kotlinorm.database.SqlManager.renderStatement
import com.kotlinorm.database.SqlManager.statementsOf
import com.kotlinorm.enums.DBType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import kotlin.jvm.JvmName
import kotlin.reflect.typeOf


context(dataSource: KronosDataSourceWrapper)
@JvmName("queryTableExistenceInContext")
fun queryTableExistence(tableName: String): Boolean = queryTableExistence(tableName, dataSource)

/**
 * 查询数据库中指定表是否存在。
 * 根据不同的数据库类型构造并执行相应的 SQL 查询，返回查询结果表示表是否存在。
 *
 * @param tableName String 表名。
 * @return Boolean 表示表是否存在的布尔值。
 */
fun queryTableExistence(tableName: String, dataSource: KronosDataSourceWrapper): Boolean =
    (dataSource.first(metadataTask(dataSource, tableName, statementsOf(dataSource.dbType).tableExists(), typeOf<Int>()))
        as Int) > 0

context(dataSource: KronosDataSourceWrapper)
@JvmName("queryTableCommentInContext")
fun queryTableComment(tableName: String): String = queryTableComment(tableName, dataSource)

fun queryTableComment(tableName: String, dataSource: KronosDataSourceWrapper): String {
    val statement = statementsOf(dataSource.dbType).tableComment() ?: return ""
    return dataSource.first(metadataTask(dataSource, tableName, statement, typeOf<String?>())) as String? ?: ""
}

context(dataSource: KronosDataSourceWrapper)
@JvmName("queryTableColumnsInContext")
fun queryTableColumns(tableName: String): List<Field> = queryTableColumns(tableName, dataSource)

fun queryTableColumns(tableName: String, dataSource: KronosDataSourceWrapper): List<Field> {
    val statements = statementsOf(dataSource.dbType)
    @Suppress("UNCHECKED_CAST")
    val rows = dataSource.toList(
        metadataTask(dataSource, tableName, statements.tableColumns(tableName), typeOf<Map<String, Any?>>())
    ) as List<Map<String, Any>>
    return statements.mapColumns(tableName, rows)
}

context(dataSource: KronosDataSourceWrapper)
@JvmName("queryTableIndexesInContext")
fun queryTableIndexes(tableName: String): List<KTableIndex> = queryTableIndexes(tableName, dataSource)

fun queryTableIndexes(tableName: String, dataSource: KronosDataSourceWrapper): List<KTableIndex> {
    val statements = statementsOf(dataSource.dbType)
    @Suppress("UNCHECKED_CAST")
    val rows = dataSource.toList(
        metadataTask(dataSource, tableName, statements.tableIndexes(tableName), typeOf<Map<String, Any?>>())
    ) as List<Map<String, Any>>
    return statements.mapIndexes(tableName, rows)
}

private fun metadataTask(
    dataSource: KronosDataSourceWrapper,
    tableName: String,
    statement: com.kotlinorm.syntax.statement.SqlQuery,
    targetType: kotlin.reflect.KType = typeOf<Map<String, Any?>>()
): KronosAtomicQueryTask {
    val statements = statementsOf(dataSource.dbType)
    val rendered = renderStatement(
        dataSource = dataSource,
        statement = statement,
        parameterValues = mapOf(
            "tableName" to tableName,
            "dbName" to statements.databaseName(dataSource)
        )
    )
    return KronosAtomicQueryTask(
        rendered.sql,
        rendered.parameters,
        statement = statement,
        targetType = targetType,
        listParameterOccurrences = rendered.listParameterOccurrences
    )
}


data class TableColumnDiff(
    val toAdd: List<Pair<Field, Field?>>, // 新增字段与其前一个字段
    val toModified: List<Triple<Field, Field?, Field>>, // (expected, previous, current)
    val toDelete: List<Field>
)

data class TableIndexDiff(
    val toAdd: List<KTableIndex>,
    val toDelete: List<KTableIndex>
)

/**
 * Compares the expected and current table columns to determine the differences.
 *
 * This function identifies columns that need to be added, modified, or deleted
 * by comparing the expected columns with the current columns in the database.
 *
 * @param dbType The type of the database.
 * @param expect The list of expected columns.
 * @param current The list of current columns in the database.
 * @return A `TableColumnDiff` object containing the columns to add, modify, and delete.
 */
fun columnDiffer(
    dbType: DBType,
    expect: List<Field>,
    current: List<Field>
): TableColumnDiff {
    val statements = statementsOf(dbType)
    fun String.columnKey(): String = statements.canonicalColumnName(this)

    val currentByName = current.associateBy { it.columnName.columnKey() }
    val expectedNames = expect.map { it.columnName.columnKey() }.toSet()
    val currentNames = currentByName.keys

    val toAdd = expect.mapIndexedNotNull { index, col ->
        if (col.columnName.columnKey() !in currentNames) {
            Pair(col, if (index == 0) null else expect[index - 1])
        } else null
    }

    val need2Move = if (statements.supportsColumnReordering) moveColumn(expect, current, dbType) else emptyList()
    val toModified = expect.mapIndexedNotNull { index, col ->
        val tableColumn = currentByName[col.columnName.columnKey()]
        if (tableColumn != null && (!statements.sameColumnDefinition(col, tableColumn) || col.columnName.columnKey() in need2Move)
        ) {
            Triple(col, if (index == 0) null else expect[index - 1], tableColumn)
        } else null
    }

    val toDelete = current.filter { col -> col.columnName.columnKey() !in expectedNames }

    return TableColumnDiff(toAdd, toModified, toDelete)
}

/**
 * Compares the expected and current table indexes to determine the differences.
 *
 * This function identifies indexes that need to be added or deleted
 * by comparing the expected indexes with the current indexes in the database.
 *
 * @param expect The list of expected indexes.
 * @param current The list of current indexes in the database.
 * @param dbType The database dialect used to compare index definitions.
 * @return A `TableIndexDiff` object containing the indexes to add and delete.
 */
fun indexDiffer(
    expect: List<KTableIndex>,
    current: List<KTableIndex>,
    dbType: DBType? = null
): TableIndexDiff {
    val sameDefinition = dbType?.let { statementsOf(it)::sameIndexDefinition }
        ?: { expected: KTableIndex, actual: KTableIndex -> expected == actual }

    val toAdd = expect.filter { expected -> current.none { sameDefinition(expected, it) } }
    val toDelete = current.filter { actual -> expect.none { sameDefinition(it, actual) } }

    return TableIndexDiff(toAdd, toDelete)
}

/**
 * Determines the columns that need to be moved by comparing the expected and current columns.
 *
 * This function identifies columns that need to be moved to match the expected order.
 * It compares the expected columns with the current columns and returns a list of column names
 * that need to be moved.
 *
 * @param expect The list of expected columns.
 * @param current The list of current columns in the database.
 * @return A list of column names that need to be moved.
 */
fun moveColumn(
    expect: List<Field>,
    current: List<Field>,
    dbType: DBType? = null
): List<String> {
    val canonicalColumnName = dbType?.let { statementsOf(it)::canonicalColumnName } ?: { name: String -> name }
    fun String.columnKey(): String = canonicalColumnName(this)

    // 取交集
    val expectedNames = expect.map { it.columnName.columnKey() }.toSet()
    val currentNames = current.map { it.columnName.columnKey() }.toSet()

    val filteredExpect = expectedNames.intersect(currentNames).toList()
    val filteredCurrent = currentNames.intersect(expectedNames).toList()

    val lFields = mutableListOf<String>()
    val rFields = mutableListOf<String>()

    val size = filteredExpect.size
    if (size == 0) return lFields

    var l = 0
    var r = size - 1

    repeat(size) {
        // 正向查找向前移动的字段
        processLeft(filteredExpect, filteredCurrent, lFields, l)
        if (l < size) l++

        // 逆向查找向后移动的字段
        processRight(filteredExpect, filteredCurrent, rFields, r)
        if (r >= 0) r--
    }

    // 选择两种移动方式中移动字段较少的
    return if (lFields.size < rFields.size) lFields else rFields
}

private fun processLeft(
    filteredExpect: List<String>,
    filteredCurrent: List<String>,
    lFields: MutableList<String>,
    lStart: Int
) {
    var l = lStart
    if (l < filteredCurrent.size && filteredExpect[l] != filteredCurrent[l] && !lFields.contains(filteredCurrent[l])) {
        lFields.add(filteredExpect[l])
    } else {
        while (l < filteredCurrent.size && lFields.contains(filteredCurrent[l])) {
            l++
        }
    }
}

private fun processRight(
    filteredExpect: List<String>,
    filteredCurrent: List<String>,
    rFields: MutableList<String>,
    rStart: Int
) {
    var r = rStart
    if (r >= 0 && filteredExpect[filteredExpect.size - r - 1] != filteredCurrent[r] && !rFields.contains(filteredCurrent[r])) {
        rFields.add(filteredExpect[filteredExpect.size - r - 1])
    } else {
        while (r >= 0 && rFields.contains(filteredCurrent[r])) {
            r--
        }
    }
}


fun TableColumnDiff.doLog(tableName: String) {
    logging.logger("tableSync").infoIfEnabled {
        log {
            +"Start sync table $tableName:"
            -"Add fields\t"[black, bold]
            +toAdd.joinToString(", ") { it.first.columnName }.ifEmpty { "None" }[green]
            -"Modify fields\t"[black, bold]
            +toModified.joinToString(", ") { it.first.columnName }
                .ifEmpty { "None" }[yellow]
            -"Delete fields\t"[black, bold]
            +toDelete.joinToString(", ") { it.columnName }.ifEmpty { "None" }[red]
        }
    }
}
