package com.kotlinorm.testutils

import com.kotlinorm.Kronos
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.enums.DBType
import com.kotlinorm.wrappers.*

/**
 * Base class for Kronos tests with common initialization
 * 
 * Provides pre-configured Kronos instances for different databases.
 * Subclasses can simply extend the appropriate base class instead of 
 * repeating the init block in every test.
 */
abstract class KronosTestBase(dbType: DBType) {
    companion object {
        private var initialized = false

        private fun wrapperFor(dbType: DBType) = when (dbType) {
            DBType.Mysql -> SampleMysqlJdbcWrapper.sampleMysqlJdbcWrapper
            DBType.Postgres -> SamplePostgresJdbcWrapper()
            DBType.Oracle -> SampleOracleJdbcWrapper
            DBType.SQLite -> SampleSqliteJdbcWrapper
            DBType.Mssql -> SampleSqlServerJdbcWrapper
            else -> SampleMysqlJdbcWrapper.sampleMysqlJdbcWrapper
        }

        @Synchronized
        fun ensureInitialized(dbType: DBType) {
            if (!initialized) {
                with(Kronos) {
                    naming.column = Naming.LINE_HUMP
                    naming.table = Naming.LINE_HUMP
                    dataSource = { wrapperFor(dbType) }
                }
                initialized = true
            }
            // Always switch dataSource to the correct DB type
            Kronos.dataSource = { wrapperFor(dbType) }
        }
    }

    init {
        ensureInitialized(dbType)
    }
}

/**
 * Base class for MySQL tests
 * Usage: class MyTest : MysqlTestBase()
 */
abstract class MysqlTestBase : KronosTestBase(DBType.Mysql)

/**
 * Base class for PostgreSQL tests
 * Usage: class MyTest : PostgresTestBase()
 */
abstract class PostgresTestBase : KronosTestBase(DBType.Postgres)

/**
 * Base class for Oracle tests
 * Usage: class MyTest : OracleTestBase()
 */
abstract class OracleTestBase : KronosTestBase(DBType.Oracle)

/**
 * Base class for SQLite tests
 * Usage: class MyTest : SqliteTestBase()
 */
abstract class SqliteTestBase : KronosTestBase(DBType.SQLite)

/**
 * Base class for SQL Server tests
 * Usage: class MyTest : MssqlTestBase()
 */
abstract class MssqlTestBase : KronosTestBase(DBType.Mssql)
