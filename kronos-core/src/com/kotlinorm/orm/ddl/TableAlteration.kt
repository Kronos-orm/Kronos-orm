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
import com.kotlinorm.database.SqlManager.statementsOf
import com.kotlinorm.database.toColumnDefinition
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.statement.SqlDdlStatement
import kotlin.reflect.KProperty1

/** An explicit, ordered set of column operations on a single mapped table. */
class TableAlteration<T : KPojo> @PublishedApi internal constructor(
    private val owner: TableOperation,
    private val table: String,
    private val columns: List<Field>,
    private val primaryKey: Field?
) {
    private val dialect = statementsOf(owner.dataSource.dbType)
    private val tableName = dialect.table(table)
    private val changes = linkedMapOf<String, SqlDdlStatement.AlterTable>()

    fun addColumn(property: KProperty1<T, *>) = change(property) { field ->
        SqlDdlStatement.AlterTable.AddColumn(tableName, field.toColumnDefinition(dialect::getColumnType))
    }

    fun modifyColumn(property: KProperty1<T, *>) {
        change(property) { field ->
            require(owner.dataSource.dbType != DBType.SQLite) {
                "SQLite cannot modify $table.${field.columnName} in place"
            }
            // SQL Server stores defaults as separate constraints. ALTER COLUMN retains them.
            val column = if (owner.dataSource.dbType == DBType.Mssql) field.copy(defaultValue = null) else field
            SqlDdlStatement.AlterTable.ModifyColumn(tableName, column.toColumnDefinition(dialect::getColumnType))
        }
    }

    fun dropColumn(property: KProperty1<T, *>) = change(property) { field ->
        SqlDdlStatement.AlterTable.DropColumn(tableName, SqlIdentifier.of(field.columnName))
    }

    /**
     * A typed reference guarantees the Kotlin property exists, but ignored properties and
     * relationships have no physical column. Manual mappings may also assign two columns
     * to the same property. Diagnose these separately before checking dialect capabilities.
     */
    private fun mappedColumn(property: KProperty1<T, *>): Field {
        val matches = columns.filter { it.isColumn && it.name == property.name }
        require(matches.isNotEmpty()) { "No mapped column for $table.${property.name}" }
        require(matches.size == 1) {
            "Ambiguous column mapping for $table.${property.name}: ${matches.joinToString { it.columnName }}"
        }
        return matches.single()
    }

    /**
     * Resolve a Kotlin property to one mapped column before adding the statement to the plan.
     * Match the key by both property and SQL name because the runtime strategy can override
     * the key annotation. Reject duplicate changes before any DDL reaches the database.
     */
    private fun change(property: KProperty1<T, *>, statement: (Field) -> SqlDdlStatement.AlterTable) {
        val field = mappedColumn(property)
        // The property and the physical name can differ after applying the naming strategy.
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
