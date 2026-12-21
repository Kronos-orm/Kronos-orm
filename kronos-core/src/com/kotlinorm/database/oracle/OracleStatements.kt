/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.kotlinorm.database.oracle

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
import com.kotlinorm.enums.KColumnType.*
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.statement.SqlDdlStatement
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlStatement
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias

object OracleStatements : DatabaseStatements() {
    override val defaultIndexType: String = "NORMAL"
    override val defaultIndexMethod: String = ""

    override fun canonicalColumnName(name: String): String = name.uppercase()

    override fun sameColumnDefinition(expected: Field, current: Field): Boolean =
        getColumnType(expected.type, expected.length, expected.scale) ==
            getColumnType(current.type, current.length, current.scale) &&
            expected.sameColumnAttributesAs(current)

    override fun databaseName(wrapper: KronosDataSourceWrapper): String = wrapper.userName.uppercase()

    override fun table(tableName: String) = SqlIdentifier.of(tableName.uppercase())

    override fun tableExists(): SqlQuery = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw("COUNT(*)"))),
        from = listOf(SqlTable.Ident("all_tables")),
        where = SqlExpr.Binary(
            SqlExpr.Binary(SqlExpr.UnsafeRaw("owner"), SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("dbName"))),
            SqlBinaryOperator.And,
            SqlExpr.Binary(
                SqlExpr.UnsafeRaw("table_name"),
                SqlBinaryOperator.Equal,
                SqlExpr.Function(name = SqlIdentifier.of("UPPER"), args = listOf(SqlExpr.Parameter(SqlParameter.Named("tableName"))))
            )
        )
    )

    override fun tableComment(): SqlQuery = SqlQuery.Select(
        select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw("comments"))),
        from = listOf(SqlTable.Ident("all_tab_comments")),
        where = SqlExpr.Binary(
            SqlExpr.Binary(SqlExpr.UnsafeRaw("owner"), SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("dbName"))),
            SqlBinaryOperator.And,
            SqlExpr.Binary(
                SqlExpr.UnsafeRaw("table_name"),
                SqlBinaryOperator.Equal,
                SqlExpr.Function(name = SqlIdentifier.of("UPPER"), args = listOf(SqlExpr.Parameter(SqlParameter.Named("tableName"))))
            )
        )
    )

    override fun tableColumns(tableName: String): SqlQuery = SqlQuery.Select(
        select = listOf(
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.column_name AS COLUMN_NAME")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.data_type AS DATA_TYPE")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.data_length AS LENGTH")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.data_precision AS PRECISION")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.data_scale AS SCALE")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.nullable AS IS_NULLABLE")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("cols.data_default AS COLUMN_DEFAULT")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("CASE WHEN EXISTS (SELECT 1 FROM all_cons_columns cons_cols JOIN all_constraints cons ON cons.owner = cons_cols.owner AND cons.constraint_name = cons_cols.constraint_name AND cons.table_name = cons_cols.table_name WHERE cons.constraint_type = 'P' AND cons_cols.owner = cols.owner AND cons_cols.table_name = cols.table_name AND cons_cols.column_name = cols.column_name) THEN '1' ELSE '0' END AS PRIMARY_KEY")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("(SELECT comments FROM all_col_comments cc WHERE cc.owner = cols.owner AND cc.table_name = cols.table_name AND cc.column_name = cols.column_name) AS COLUMN_COMMENT"))
        ),
        from = listOf(SqlTable.Ident("all_tab_columns", alias = SqlTableAlias("cols"))),
        where = SqlExpr.Binary(
            SqlExpr.Binary(
                SqlExpr.UnsafeRaw("cols.table_name"),
                SqlBinaryOperator.Equal,
                SqlExpr.Function(name = SqlIdentifier.of("UPPER"), args = listOf(SqlExpr.Parameter(SqlParameter.Named("tableName"))))
            ),
            SqlBinaryOperator.And,
            SqlExpr.Binary(SqlExpr.UnsafeRaw("cols.owner"), SqlBinaryOperator.Equal, SqlExpr.Parameter(SqlParameter.Named("dbName")))
        )
    )

    override fun tableIndexes(tableName: String): SqlQuery = SqlQuery.Select(
        select = listOf(
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("i.INDEX_NAME AS NAME")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("ic.COLUMN_NAME AS COLUMN_NAME")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("ic.COLUMN_POSITION AS SEQ_IN_INDEX")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("i.UNIQUENESS AS UNIQUENESS")),
            SqlSelectItem.Expr(SqlExpr.UnsafeRaw("i.INDEX_TYPE AS INDEX_TYPE"))
        ),
        from = listOf(
            SqlTable.Ident("ALL_INDEXES", alias = SqlTableAlias("i")),
            SqlTable.Ident("ALL_IND_COLUMNS", alias = SqlTableAlias("ic"))
        ),
        where = SqlExpr.UnsafeRaw(
            "i.OWNER = ic.INDEX_OWNER AND i.INDEX_NAME = ic.INDEX_NAME " +
                "AND i.TABLE_NAME = UPPER(:tableName) AND i.OWNER = :dbName " +
                "AND i.INDEX_NAME NOT LIKE UPPER('SYS_%')"
        )
    )

    override fun mapColumns(tableName: String, rows: List<Map<String, Any>>): List<Field> =
        rows.map {
            val dataType = it.cell("DATA_TYPE").toString()
            val precision = it.cell("PRECISION").asInt()
            val scale = it.cell("SCALE").asInt()
            val length = if (dataType.equals("NUMBER", ignoreCase = true) && precision > 0) {
                precision
            } else {
                it.cell("LENGTH").asInt()
            }
            val defaultValue = it.cell("COLUMN_DEFAULT")?.toString()
            Field(
                columnName = it.cell("COLUMN_NAME").toString().lowercase(),
                type = getKColumnType(dataType, length, scale),
                length = length,
                scale = scale,
                tableName = tableName.uppercase(),
                nullable = it.cell("IS_NULLABLE") == "Y",
                primaryKey = when {
                    it.cell("PRIMARY_KEY") == "0" -> PrimaryKeyType.NOT
                    defaultValue?.endsWith(".nextval") == true -> PrimaryKeyType.IDENTITY
                    else -> PrimaryKeyType.DEFAULT
                },
                defaultValue = defaultValue?.takeUnless { value -> value.endsWith(".nextval") },
                kDoc = it.cell("COLUMN_COMMENT") as String?
            )
        }

    override fun mapIndexes(tableName: String, rows: List<Map<String, Any>>): List<KTableIndex> =
        rows.groupBy { it.cell("NAME").toString() }.mapNotNull { (indexName, columns) ->
            val first = columns.firstOrNull() ?: return@mapNotNull null
            KTableIndex(
                name = indexName,
                columns = columns.sortedBy { it.cell("SEQ_IN_INDEX").asInt() }
                    .map { it.cell("COLUMN_NAME").toString().lowercase() }
                    .toTypedArray(),
                type = if (first.cell("UNIQUENESS") == "UNIQUE") "UNIQUE" else "NORMAL",
                method = first.cell("INDEX_TYPE")?.toString()?.takeUnless { it.equals("NORMAL", ignoreCase = true) }.orEmpty()
            )
        }

    override fun createTable(input: DatabaseCreateTable): List<SqlStatement> {
        val table = table(input.tableName)
        return listOf(
            SqlDdlStatement.CreateTable(
                tableName = table,
                columns = input.columns.map { it.oracleColumnDefinition() }
            )
        ) + input.indexes.map { it.toCreateIndexStatement(table) } +
            input.columns.filter { !it.kDoc.isNullOrEmpty() }.map {
                SqlDdlStatement.CommentOnColumn(table, SqlIdentifier.of(it.columnName.uppercase()), it.kDoc)
            } +
            listOfNotNull(input.tableComment?.takeIf { it.isNotEmpty() }?.let {
                SqlDdlStatement.CommentOnTable(table, it)
            })
    }

    override fun dropTable(tableName: String, ifExists: Boolean): List<SqlStatement> =
        listOf(SqlDdlStatement.DropTable(table(tableName), ifExists = false))

    override fun truncateTable(tableName: String, restartIdentity: Boolean): List<SqlStatement> =
        listOf(SqlDmlStatement.Truncate(SqlTable.Ident(tableName.uppercase(), identifier = table(tableName))))

    override fun syncTable(input: DatabaseSyncTable): List<SqlStatement> {
        val table = table(input.tableName)
        return buildList {
            if (input.originalTableComment.orEmpty() != input.tableComment.orEmpty()) {
                add(SqlDdlStatement.CommentOnTable(table, input.tableComment.orEmpty()))
            }
            addAll(input.indexes.toDelete.map { SqlDdlStatement.DropIndex(SqlIdentifier.of(it.name)) })
            addAll(input.columns.toDelete.map { SqlDdlStatement.AlterTable.DropColumn(table, SqlIdentifier.of(it.columnName.uppercase())) })
            addAll(input.columns.toModified.map { (column, _, current) ->
                SqlDdlStatement.AlterTable.ModifyColumn(table, column.oracleColumnDefinition())
            })
            addAll(input.columns.toAdd.map { SqlDdlStatement.AlterTable.AddColumn(table, it.first.oracleColumnDefinition()) })
            input.columns.toModified.forEach { (column, _, current) ->
                if (column.kDoc.orEmpty() != current.kDoc.orEmpty()) {
                    add(SqlDdlStatement.CommentOnColumn(table, SqlIdentifier.of(column.columnName.uppercase()), column.kDoc))
                }
            }
            addAll(input.indexes.toAdd.map { it.toCreateIndexStatement(table) })
        }
    }

    private fun Field.oracleColumnDefinition() =
        toColumnDefinition(::getColumnType).copy(name = SqlIdentifier.of(columnName.uppercase()))

    private const val MAX_TIME_PRECISION = 9

    private val physicalNames = mapOf(
        // The catalog reader distinguishes integer widths by NUMBER precision.
        BIT to "NUMBER(1)", TINYINT to "NUMBER(3)", SMALLINT to "NUMBER(5)",
        MEDIUMINT to "NUMBER(7)", BIGINT to "NUMBER(19)", SERIAL to "NUMBER", YEAR to "NUMBER(4)",
        REAL to "BINARY_FLOAT", DOUBLE to "BINARY_DOUBLE",
        VARCHAR to "VARCHAR2", NVARCHAR to "NVARCHAR2",
        TEXT to "CLOB", MEDIUMTEXT to "CLOB", LONGTEXT to "CLOB",
        MEDIUMBLOB to "BLOB", LONGBLOB to "BLOB", LONGVARBINARY to "BLOB",
        TIME to "TIMESTAMP(0)", DATETIME to "TIMESTAMP(6)", XML to "XMLType",
        UUID to "CHAR(36)", ENUM to "VARCHAR2(255)", SET to "VARCHAR2(1000)",
        GEOMETRY to "SDO_GEOMETRY", POINT to "SDO_GEOMETRY", LINESTRING to "SDO_GEOMETRY",
        UNDEFINED to "VARCHAR2(255)",
    )

    /**
     * Keep Oracle storage lengths independent from the NUMBER precision used for integers.
     * DM8 reuses this mapping, including Oracle's distinct VARCHAR2 and NVARCHAR2 names.
     */
    override fun getColumnType(type: KColumnType, length: Int, scale: Int): String {
        val name = physicalNames[type] ?: type.type
        return when (type) {
            // Exact numeric types differ in how a missing scale affects the declared precision.
            INT, DECIMAL, NUMERIC -> exactNumberType(type, length, scale)
            FLOAT -> precisionColumnType(name, length, unsized = "BINARY_DOUBLE")
            CHAR, NCHAR, VARCHAR, NVARCHAR -> sizedColumnType(name, length)
            BINARY, VARBINARY -> sizedColumnType("RAW", length, defaultLength = 2000)
            TIMESTAMP -> "TIMESTAMP(${scale.coerceIn(0, MAX_TIME_PRECISION)})"
            else -> name
        }
    }

    /** NUMERIC retains its default precision unless both precision and scale are positive. */
    private fun exactNumberType(type: KColumnType, precision: Int, scale: Int): String = when (type) {
        INT -> sizedColumnType("NUMBER", precision, defaultLength = 10)
        DECIMAL -> decimalColumnType("NUMBER", precision, scale, defaultPrecision = 10)
        NUMERIC -> if (precision > 0 && scale > 0) "NUMERIC($precision,$scale)" else "NUMERIC(10,0)"
        else -> error("Not an exact Oracle number: $type")
    }

    private fun getKColumnType(type: String, length: Int, scale: Int): KColumnType =
        when {
            type.startsWith("TIMESTAMP", ignoreCase = true) -> TIMESTAMP
            else -> when (type.uppercase()) {
                "NUMBER" -> when (length) {
                    1 -> BIT
                    3 -> TINYINT
                    5 -> SMALLINT
                    7 -> MEDIUMINT
                    19 -> BIGINT
                    else -> INT
                }
                "VARCHAR2" -> VARCHAR
                else -> KColumnType.fromString(type)
            }
        }
}
