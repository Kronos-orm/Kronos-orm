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

package com.kotlinorm.orm.ddl

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.statement.SqlDdlStatement
import kotlin.reflect.KProperty1

/** An explicit, ordered set of column operations on a single mapped table. */
class TableAlteration<T : KPojo> @PublishedApi internal constructor(
    private val owner: TableOperation,
    private val table: String,
    private val columns: List<Field>,
    private val primaryKey: Field?
) {
    private val changes = linkedMapOf<String, SqlDdlStatement.AlterTable>()

    fun addColumn(property: KProperty1<T, *>) = change(property) { field ->
        owner.buildAddColumnStatement(table, with(owner) { field.toSqlColumnDefinition() })
    }

    fun modifyColumn(property: KProperty1<T, *>) {
        require(owner.dataSource.dbType != DBType.SQLite) { "SQLite cannot modify a column in place" }
        change(property) { field ->
            owner.buildModifyColumnStatement(table, with(owner) { field.toSqlColumnDefinition() })
        }
    }

    fun dropColumn(property: KProperty1<T, *>) = change(property) { field ->
        owner.buildDropColumnStatement(table, field.columnName)
    }

    private fun change(property: KProperty1<T, *>, statement: (Field) -> SqlDdlStatement.AlterTable) {
        val field = requireNotNull(columns.singleOrNull { it.isColumn && it.name == property.name }) {
            "No unique mapped column for $table.${property.name}"
        }
        require(
            field.primaryKey == PrimaryKeyType.NOT && field.name != primaryKey?.name &&
                !field.columnName.equals(primaryKey?.columnName, ignoreCase = true)
        ) {
            "Cannot alter primary key $table.${field.columnName}"
        }
        require(field.columnName !in changes) { "Duplicate alteration for $table.${field.columnName}" }
        changes[field.columnName] = statement(field)
    }

    @PublishedApi
    internal fun plan(): SchemaChange {
        require(changes.isNotEmpty()) { "No column alterations for $table" }
        return SchemaChange(owner, changes.values.toList(), KOperationType.ALTER)
    }
}
