/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.kotlinorm.database.mssql

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableIndex
import com.kotlinorm.database.DatabaseCreateTable
import com.kotlinorm.database.DatabaseStatements
import com.kotlinorm.database.DatabaseSyncTable
import com.kotlinorm.database.asInt
import com.kotlinorm.database.cell
import com.kotlinorm.database.decimalColumnType
import com.kotlinorm.database.precisionColumnType
import com.kotlinorm.database.sameColumnAttributesAs
import com.kotlinorm.database.sizedColumnType
import com.kotlinorm.database.toColumnDefinition
import com.kotlinorm.database.toCreateIndexStatement
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlDdlStatement
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlServerExtendedPropertyOperation
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias

object MssqlStatements : DatabaseStatements() {
    override val defaultIndexType: String = "NONCLUSTERED"
    override val defaultIndexMethod: String = ""

    override fun canonicalColumnName(name: String): String = name.uppercase()

    override fun sameColumnDefinition(expected: Field, current: Field): Boolean =
        getColumnType(expected.type, expected.length, expected.scale) ==
            getColumnType(current.type, current.length, current.scale) &&
            expected.sameColumnAttributesAs(current)

    override fun databaseName(wrapper: KronosDataSourceWrapper): String =
        wrapper.url.substringAfter("//").substringBefore(";")

    override fun table(tableName: String) = SqlIdentifier.of("dbo", tableName)

    override fun lastInsertIdFallback(insert: SqlDmlStatement.Insert, generatedKey: Field): SqlQuery =
        SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(SqlExpr.Function(SqlIdentifier.of("SCOPE_IDENTITY"))))
        )

    private fun metadataTable(schema: String, name: String, alias: String? = null): SqlTable.Ident =
        SqlTable.Ident(
            name = name,
            alias = alias?.let { SqlTableAlias(it) },
            identifier = SqlIdentifier.of(schema, name)
        )

    override fun tableExists(): SqlQuery = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw("COUNT(*)"))),
        from = listOf(
            metadataTable("sys", "tables", "t"),
            metadataTable("sys", "schemas", "s")
        ),
        where = SqlExpr.UnsafeRaw("t.schema_id = s.schema_id AND s.name = 'dbo' AND t.name = :tableName")
    )

    override fun tableComment(): SqlQuery = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CAST(ep.value AS NVARCHAR(MAX))"))),
        from = listOf(
            metadataTable("sys", "extended_properties", "ep"),
            metadataTable("sys", "tables", "t"),
            metadataTable("sys", "schemas", "s")
        ),
        where = SqlExpr.UnsafeRaw("ep.major_id = t.object_id AND t.schema_id = s.schema_id AND ep.minor_id = 0 AND ep.name = 'MS_Description' AND s.name = 'dbo' AND t.name = :tableName")
    )

    override fun tableColumns(tableName: String): SqlQuery = SqlQuery.Select(
        select = listOf(
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("c.COLUMN_NAME")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("c.DATA_TYPE")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CASE WHEN c.DATA_TYPE IN ('char', 'nchar', 'varchar', 'nvarchar') THEN c.CHARACTER_MAXIMUM_LENGTH ELSE NULL END AS CHARACTER_MAXIMUM_LENGTH")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CASE WHEN c.DATA_TYPE IN ('decimal', 'numeric') THEN c.NUMERIC_PRECISION ELSE NULL END AS NUMERIC_PRECISION")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("c.IS_NULLABLE")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("c.COLUMN_DEFAULT")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CASE WHEN EXISTS (SELECT 1 FROM INFORMATION_SCHEMA.CONSTRAINT_COLUMN_USAGE ccu INNER JOIN INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc ON ccu.Constraint_Name = tc.Constraint_Name AND tc.Constraint_Type = 'PRIMARY KEY' WHERE ccu.COLUMN_NAME = c.COLUMN_NAME AND ccu.TABLE_NAME = c.TABLE_NAME) THEN 'YES' ELSE 'NO' END AS PRIMARY_KEY")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CASE WHEN EXISTS (SELECT 1 FROM sysobjects a INNER JOIN syscolumns b ON a.id = b.id WHERE columnproperty(a.id, b.name, 'isIdentity') = 1 AND objectproperty(a.id, 'isTable') = 1 AND a.name = :tableName AND b.name = c.COLUMN_NAME) THEN 'YES' ELSE 'NO' END AS AUTOINCREAMENT")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CAST((SELECT ep.value FROM sys.extended_properties ep WHERE ep.major_id = OBJECT_ID(:tableName) AND ep.minor_id = c.ORDINAL_POSITION AND ep.name = 'MS_Description') AS NVARCHAR(MAX)) AS COLUMN_COMMENT"))
        ),
        from = listOf(metadataTable("INFORMATION_SCHEMA", "COLUMNS", "c")),
        where = SqlExpr.UnsafeRaw("c.TABLE_CATALOG = DB_NAME() AND c.TABLE_NAME = :tableName")
    )

    override fun tableIndexes(tableName: String): SqlQuery = SqlQuery.Select(
        select = listOf(
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("i.name AS name")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("c.name AS columnName")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("ic.key_ordinal AS seqInIndex")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("i.is_unique AS isUnique")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("i.type_desc AS indexType"))
        ),
        from = listOf(
            metadataTable("sys", "indexes", "i"),
            metadataTable("sys", "index_columns", "ic"),
            metadataTable("sys", "columns", "c"),
            metadataTable("sys", "tables", "t"),
            metadataTable("sys", "schemas", "s")
        ),
        where = SqlExpr.UnsafeRaw(
            "i.object_id = ic.object_id AND i.index_id = ic.index_id " +
                "AND c.object_id = ic.object_id AND c.column_id = ic.column_id " +
                "AND t.object_id = i.object_id AND s.schema_id = t.schema_id " +
                "AND s.name = 'dbo' AND t.name = :tableName " +
                "AND i.is_primary_key = 0 AND i.name IS NOT NULL"
        )
    )

    override fun mapColumns(tableName: String, rows: List<Map<String, Any>>): List<Field> =
        rows.map {
            val length = it.cell("CHARACTER_MAXIMUM_LENGTH").asInt()
            val scale = it.cell("NUMERIC_PRECISION").asInt()
            Field(
                columnName = it.cell("COLUMN_NAME").toString(),
                type = getKColumnType(it.cell("DATA_TYPE").toString(), length, scale),
                length = length,
                scale = scale,
                tableName = tableName,
                nullable = it.cell("IS_NULLABLE") == "YES",
                primaryKey = when {
                    it.cell("PRIMARY_KEY") == "NO" -> PrimaryKeyType.NOT
                    it.cell("AUTOINCREAMENT") == "YES" -> PrimaryKeyType.IDENTITY
                    else -> PrimaryKeyType.DEFAULT
                },
                defaultValue = removeOuterParentheses(it.cell("COLUMN_DEFAULT") as String?),
                kDoc = it.cell("COLUMN_COMMENT") as String?
            )
        }

    override fun mapIndexes(tableName: String, rows: List<Map<String, Any>>): List<KTableIndex> =
        rows.groupBy { it.cell("name").toString() }.mapNotNull { (indexName, columns) ->
            val first = columns.firstOrNull() ?: return@mapNotNull null
            KTableIndex(
                name = indexName,
                columns = columns.sortedBy { it.cell("seqInIndex").asInt() }
                    .map { it.cell("columnName").toString() }
                    .toTypedArray(),
                type = first.cell("indexType")?.toString().orEmpty(),
                method = if (first.cell("isUnique").asInt() == 1) "UNIQUE" else ""
            )
        }

    override fun createTable(input: DatabaseCreateTable): List<SqlStatement> {
        val table = table(input.tableName)
        return listOf(
            SqlDdlStatement.CreateTable(
                tableName = table,
                columns = input.columns.map { it.toColumnDefinition(::getColumnType) },
                ifNotExists = true
            )
        ) + input.indexes.map { it.toCreateIndexStatement(table) } +
            input.columns.filter { !it.kDoc.isNullOrEmpty() }.map {
                SqlDdlStatement.SqlServerExtendedPropertyComment(
                    tableName = table,
                    columnName = SqlIdentifier.of(it.columnName),
                    comment = it.kDoc,
                    operation = SqlServerExtendedPropertyOperation.Add
                )
            } +
            listOfNotNull(input.tableComment?.takeIf { it.isNotEmpty() }?.let {
                SqlDdlStatement.SqlServerExtendedPropertyComment(
                    tableName = table,
                    comment = it,
                    operation = SqlServerExtendedPropertyOperation.Add
                )
            })
    }

    override fun dropTable(tableName: String, ifExists: Boolean): List<SqlStatement> =
        listOf(SqlDdlStatement.DropTable(table(tableName), ifExists))

    override fun truncateTable(tableName: String, restartIdentity: Boolean): List<SqlStatement> =
        listOf(SqlDmlStatement.Truncate(SqlTable.Ident(tableName, identifier = table(tableName)), restartIdentity = false))

    override fun syncTable(input: DatabaseSyncTable): List<SqlStatement> {
        val table = table(input.tableName)
        return buildList {
            if (input.originalTableComment.orEmpty() != input.tableComment.orEmpty()) {
                add(
                    SqlDdlStatement.SqlServerExtendedPropertyComment(
                        tableName = table,
                        comment = input.tableComment,
                        operation = commentOperation(input.originalTableComment, input.tableComment)
                    )
                )
            }
            addAll(input.indexes.toDelete.map { SqlDdlStatement.DropIndex(SqlIdentifier.of(it.name), table) })
            input.columns.toDelete.forEach {
                add(SqlDdlStatement.SqlServerDropDefaultConstraint(table, SqlIdentifier.of(it.columnName)))
                add(SqlDdlStatement.AlterTable.DropColumn(table, SqlIdentifier.of(it.columnName)))
            }
            input.columns.toAdd.forEach {
                add(SqlDdlStatement.AlterTable.AddColumn(table, it.first.toColumnDefinition(::getColumnType)))
            }
            input.columns.toModified.forEach { (column, _, current) ->
                add(SqlDdlStatement.SqlServerDropDefaultConstraint(table, SqlIdentifier.of(column.columnName)))
                add(SqlDdlStatement.AlterTable.ModifyColumn(table, column.copy(defaultValue = null).toColumnDefinition(::getColumnType)))
                if (column.defaultValue.orEmpty() != current.defaultValue.orEmpty() && column.defaultValue != null) {
                    add(
                        SqlDdlStatement.AlterTable.AlterColumnDefault(
                            table,
                            SqlIdentifier.of(column.columnName),
                            SqlExpr.UnsafeRaw(column.defaultValue)
                        )
                    )
                }
                if (column.kDoc.orEmpty() != current.kDoc.orEmpty()) {
                    add(
                        SqlDdlStatement.SqlServerExtendedPropertyComment(
                            tableName = table,
                            columnName = SqlIdentifier.of(column.columnName),
                            comment = column.kDoc,
                            operation = commentOperation(current.kDoc, column.kDoc)
                        )
                    )
                }
            }
            addAll(input.indexes.toAdd.map { it.toCreateIndexStatement(table) })
        }
    }

    private fun commentOperation(original: String?, next: String?): SqlServerExtendedPropertyOperation =
        when {
            next == null -> SqlServerExtendedPropertyOperation.Drop
            original == null -> SqlServerExtendedPropertyOperation.Add
            else -> SqlServerExtendedPropertyOperation.Update
        }

    private fun removeOuterParentheses(input: String?): String? {
        var result = input ?: return null
        while (result.length > 1 && result.first() == '(' && result.last() == ')') {
            result = result.substring(1, result.length - 1)
        }
        return result
    }

    private const val MAX_VARCHAR_LENGTH = 8_000
    private const val MAX_NVARCHAR_LENGTH = 4_000

    private val physicalNames = mapOf(
        KColumnType.MEDIUMINT to "INT", KColumnType.SERIAL to "INT", KColumnType.YEAR to "INT",
        KColumnType.DOUBLE to "FLOAT(53)", KColumnType.NCHAR to "NVARCHAR", KColumnType.DATETIME to "DATETIME2",
        KColumnType.LONGVARBINARY to "VARBINARY(MAX)", KColumnType.BLOB to "VARBINARY(MAX)",
        KColumnType.MEDIUMBLOB to "VARBINARY(MAX)", KColumnType.LONGBLOB to "VARBINARY(MAX)",
        KColumnType.MEDIUMTEXT to "TEXT", KColumnType.LONGTEXT to "TEXT", KColumnType.CLOB to "TEXT",
        KColumnType.ENUM to "NVARCHAR(255)", KColumnType.SET to "NVARCHAR(255)",
        KColumnType.NCLOB to "NTEXT", KColumnType.UUID to "CHAR(36)",
        KColumnType.POINT to "GEOMETRY", KColumnType.LINESTRING to "GEOMETRY",
        KColumnType.UNDEFINED to "NVARCHAR(255)",
    )

    /**
     * Render the SQL Server storage type for both schema comparisons and DDL.
     * A positive fractional precision requires DATETIME2, while an omitted one retains DATETIME.
     */
    override fun getColumnType(type: KColumnType, length: Int, scale: Int): String {
        val name = physicalNames[type] ?: type.type
        return when (type) {
            KColumnType.FLOAT -> precisionColumnType(name, length)
            KColumnType.DECIMAL, KColumnType.NUMERIC -> decimalColumnType(name, length, scale, defaultPrecision = 18)
            KColumnType.CHAR, KColumnType.NCHAR, KColumnType.BINARY, KColumnType.VARBINARY -> sizedColumnType(name, length)
            KColumnType.VARCHAR, KColumnType.NVARCHAR -> varyingType(type, length)
            // SQL Server only uses DATETIME2 when a fractional precision is requested.
            KColumnType.TIME, KColumnType.DATETIME -> precisionColumnType(name, scale, unsized = type.type)
            else -> name
        }
    }

    /** NVARCHAR counts UTF-16 code units, so it reaches MAX at a shorter length than VARCHAR. */
    private fun varyingType(type: KColumnType, length: Int): String {
        val limit = if (type == KColumnType.NVARCHAR) MAX_NVARCHAR_LENGTH else MAX_VARCHAR_LENGTH
        return if (length > limit) "${type.type}(MAX)" else sizedColumnType(type.type, length)
    }

    private fun getKColumnType(type: String, length: Int, scale: Int): KColumnType =
        KColumnType.fromString(type)
}
