/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.statement.SqlConflictTarget
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlInsertMode
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlReturning
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlUpsertAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrettyMutationTest {
    private val ledger = table("ledger")
    private val returning = SqlReturning(listOf(SqlSelectItem.Expr(col("id"))))
    private val upsert = SqlDmlStatement.Upsert(
        table = ledger,
        columns = cols("amount", "id"),
        values = listOf(named("amount"), named("id")),
        primaryKeys = cols("id")
    )

    /** All fixtures here have no whitespace in literals or identifiers. Only formatting may differ. */
    private fun assertSameTokens(statement: SqlDmlStatement, dialect: SqlDialect) {
        val pretty = statement.toPrettySql(dialect)
        assertEquals(statement.toSql(dialect), pretty.replace(Regex("\\s+"), " "), pretty)
    }

    @Test
    fun insertFromQueryWithoutColumnListPreservesReturning() {
        val query = SqlQuery.Select(from = listOf(table("daily")))
        val insert = SqlDmlStatement.Insert(ledger, mode = SqlInsertMode.Subquery(query), returning = returning)
        assertSameTokens(insert, SqlDialect.PostgreSql)
        assertEquals("INSERT INTO \"ledger\"\nSELECT\n  *\nFROM\n  \"daily\"\nRETURNING \"id\"", insert.toPrettySql())
    }

    @Test
    fun wholeTableMutationsDoNotInventPredicates() {
        val update = SqlDmlStatement.Update(ledger, listOf(set("amount", num("0"))), returning = returning)
        val delete = SqlDmlStatement.Delete(ledger, returning = returning)
        assertSameTokens(update, SqlDialect.PostgreSql)
        assertSameTokens(delete, SqlDialect.SQLite)
        assertEquals("DELETE FROM \"ledger\"\nRETURNING \"id\"", delete.toPrettySql())
    }

    @Test
    fun postgresCanIgnoreOneNamedConstraint() {
        val ignore = upsert.copy(
            conflictTarget = SqlConflictTarget(constraintName = id("unique_id")),
            action = SqlUpsertAction.DoNothing,
            returning = returning
        )
        assertSameTokens(ignore, SqlDialect.PostgreSql)
        assertTrue("ON CONFLICT ON CONSTRAINT \"unique_id\" DO NOTHING" in ignore.toPrettySql(SqlDialect.PostgreSql))
    }

    /** The partial index predicate identifies the conflict. A second predicate guards the update. */
    @Test
    fun postgresPreservesBothPredicatesWhenTargetDefaultsToThePrimaryKey() {
        val guarded = upsert.copy(
            conflictTarget = SqlConflictTarget(where = col("id").gt(num("0"))),
            action = SqlUpsertAction.Update(listOf(set("amount", named("value"))), col("amount").lt(num("10")))
        )
        assertSameTokens(guarded, SqlDialect.PostgreSql)
        val sql = guarded.toPrettySql(SqlDialect.PostgreSql)
        assertTrue("ON CONFLICT (\"id\") WHERE \"id\" > 0 DO UPDATE" in sql)
        assertTrue(sql.endsWith("WHERE\n  \"amount\" < 10"))
    }

    @Test
    fun mysqlNoOpUsesTheKeyOrTheFirstColumnWhenNoKeyExists() {
        val ignore = upsert.copy(action = SqlUpsertAction.DoNothing)
        val withoutKey = ignore.copy(primaryKeys = emptyList())
        assertSameTokens(ignore, SqlDialect.MySql)
        assertSameTokens(withoutKey, SqlDialect.MySql)
        assertTrue(ignore.toPrettySql(SqlDialect.MySql).endsWith("`id` = `id`"))
        assertTrue(withoutKey.toPrettySql(SqlDialect.MySql).endsWith("`amount` = `amount`"))
    }

    @Test
    fun explicitUpdateValuesStayIndependentOfTheIncomingRow() {
        val fixed = upsert.copy(action = SqlUpsertAction.Update(listOf(set("amount", num("7")))))
        assertSameTokens(fixed, SqlDialect.MySql)
        assertSameTokens(fixed, SqlDialect.H2)
        assertTrue("\"amount\" = 7" in fixed.toPrettySql(SqlDialect.H2))
    }

    @Test
    fun sqliteIgnoreKeepsTheExistingRowAndReturnsOnlyInsertedKeys() {
        val ignore = upsert.copy(action = SqlUpsertAction.DoNothing, returning = returning)
        assertSameTokens(ignore, SqlDialect.SQLite)
        val sql = ignore.toPrettySql(SqlDialect.SQLite)
        assertTrue(sql.startsWith("INSERT OR IGNORE INTO "))
        assertTrue(sql.endsWith("\nRETURNING \"id\""))
    }

    /**
     * Use a non-key conflict target so that replacing it with the primary key is observable.
     * Both predicates and both assignments must survive custom indentation and RETURNING.
     */
    @Test
    fun sqliteConditionalUpdateRetainsIndexPredicateAndUpdateGuard() {
        val update = upsert.copy(
            conflictTarget = SqlConflictTarget(columns = cols("amount"), where = col("amount").gt(num("0"))),
            action = SqlUpsertAction.Update(
                listOf(set("id", named("nextId")), set("amount", num("7"))),
                col("id").lt(num("10"))
            ),
            returning = returning
        )
        assertSameTokens(update, SqlDialect.SQLite)
        val sql = PrettySqlRenderer(SqlDialect.SQLite, indent = "    ").renderStatement(update)
        assertTrue("ON CONFLICT (\"amount\") WHERE \"amount\" > 0 DO UPDATE SET" in sql)
        assertTrue("\n    \"id\" = :nextId,\n    \"amount\" = 7" in sql)
        assertTrue(sql.endsWith("WHERE\n    \"id\" < 10\nRETURNING \"id\""))
    }

    @Test
    fun ignoreConflictOnlyProducesAnInsertBranchForMerge() {
        val ignore = upsert.copy(action = SqlUpsertAction.DoNothing)
        for (dialect in listOf(SqlDialect.Standard, SqlDialect.H2, SqlDialect.Oracle, SqlDialect.SqlServer)) {
            val sql = ignore.toPrettySql(dialect)
            assertFalse("WHEN MATCHED" in sql, sql)
            assertTrue("WHEN NOT MATCHED THEN INSERT" in sql, sql)
        }
    }
}
