/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.expr.SqlType
import com.kotlinorm.syntax.statement.SqlColumnDefinition
import com.kotlinorm.syntax.statement.SqlDdlStatement
import com.kotlinorm.syntax.statement.SqlPrimaryKeyMode
import kotlin.test.Test
import kotlin.test.assertEquals

class DialectSchemaTest {
    private val key = SqlColumnDefinition(id("id"), SqlType.Named("INTEGER"), nullable = false, primaryKey = SqlPrimaryKeyMode.Identity)
    private val flag = SqlColumnDefinition(id("flag"), SqlType.Named("INTEGER"), defaultValue = num("0"))
    private val ledger = SqlDdlStatement.CreateTable(id("ledger"), listOf(key, flag))

    @Test
    fun generatedKeysUseEachDialectsIdentitySyntax() {
        assertEquals(
            "CREATE TABLE `ledger` (`id` INTEGER NOT NULL PRIMARY KEY AUTO_INCREMENT, `flag` INTEGER DEFAULT 0)",
            ledger.toSql(SqlDialect.MySql)
        )
        assertEquals(
            """CREATE TABLE "ledger" ("id" INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, "flag" INTEGER DEFAULT 0)""",
            ledger.toSql(SqlDialect.SQLite)
        )
    }

    @Test
    fun generatedKeysComeBeforeTheNullConstraintOnEnterpriseDialects() {
        assertEquals(
            """CREATE TABLE "LEDGER" ("ID" INTEGER GENERATED ALWAYS AS IDENTITY NOT NULL PRIMARY KEY, "FLAG" INTEGER DEFAULT 0)""",
            ledger.toSql(SqlDialect.Oracle)
        )
        assertEquals(
            "CREATE TABLE [ledger] ([id] INTEGER IDENTITY NOT NULL PRIMARY KEY, [flag] INTEGER DEFAULT 0)",
            ledger.toSql(SqlDialect.SqlServer)
        )
    }

    @Test
    fun mysqlOmitsAbsentAndBlankIndexOptions() {
        val index = SqlDdlStatement.CreateIndex(id("lookup"), id("ledger"), cols("flag"))
        val plain = "CREATE INDEX `lookup` ON `ledger` (`flag`)"
        assertEquals(plain, index.toSql(SqlDialect.MySql))
        assertEquals(plain, index.copy(type = " ", method = "").toSql(SqlDialect.MySql))
        assertEquals(
            "CREATE UNIQUE INDEX `lookup` ON `ledger` (`flag`) USING BTREE",
            index.copy(unique = true, method = "BTREE").toSql(SqlDialect.MySql)
        )
    }

    @Test
    fun mysqlIndexTypeAndExistenceGuardHaveSeparatePositions() {
        val index = SqlDdlStatement.CreateIndex(id("search"), id("article"), cols("title", "body"), type = "FULLTEXT")
        assertEquals(
            "CREATE FULLTEXT INDEX IF NOT EXISTS `search` ON `article` (`title`, `body`)",
            index.copy(ifNotExists = true).toSql(SqlDialect.MySql)
        )
        val clear = SqlDdlStatement.AlterTable.SetTableComment(id("ledger"), null)
        assertEquals("ALTER TABLE `ledger` COMMENT = ''", clear.toSql(SqlDialect.MySql))
    }

    @Test
    fun addColumnOmitsPositionWhenUnspecified() {
        val add = SqlDdlStatement.AlterTable.AddColumn(id("ledger"), flag)
        assertEquals("ALTER TABLE `ledger` ADD COLUMN `flag` INTEGER DEFAULT 0", add.toSql(SqlDialect.MySql))
        assertEquals("""ALTER TABLE "LEDGER" ADD "FLAG" INTEGER DEFAULT 0""", add.toSql(SqlDialect.Oracle))
        assertEquals("ALTER TABLE [ledger] ADD [flag] INTEGER DEFAULT 0", add.toSql(SqlDialect.SqlServer))
    }

    @Test
    fun typeChangesPreserveTheDialectSpecificAlterVerb() {
        val change = SqlDdlStatement.AlterTable.ModifyColumn(id("ledger"), flag.copy(defaultValue = null))
        assertEquals("ALTER TABLE `ledger` MODIFY COLUMN `flag` INTEGER", change.toSql(SqlDialect.MySql))
        assertEquals("""ALTER TABLE "ledger" ALTER COLUMN "flag" TYPE INTEGER""", change.toSql(SqlDialect.PostgreSql))
        assertEquals("""ALTER TABLE "ledger" ALTER COLUMN "flag" INTEGER""", change.toSql(SqlDialect.H2))
        assertEquals("ALTER TABLE [ledger] ALTER COLUMN [flag] INTEGER", change.toSql(SqlDialect.SqlServer))
    }

    @Test
    fun sqliteVacuumCanTargetTheCurrentDatabaseOrAnAttachedCopy() {
        assertEquals("VACUUM", SqlDdlStatement.Vacuum().toSql(SqlDialect.SQLite))
        val backup = SqlDdlStatement.Vacuum(id("audit"), str("backup.db"))
        assertEquals("""VACUUM "audit" INTO 'backup.db'""", backup.toSql(SqlDialect.SQLite))
    }
}
