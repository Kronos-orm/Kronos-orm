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

package com.kotlinorm.database

import com.kotlinorm.database.dm8.Dm8Statements
import com.kotlinorm.database.h2.H2Statements
import com.kotlinorm.database.mssql.MssqlStatements
import com.kotlinorm.database.mysql.MysqlStatements
import com.kotlinorm.database.oracle.OracleStatements
import com.kotlinorm.database.postgres.PostgresqlStatements
import com.kotlinorm.database.sqlite.SqliteStatements
import com.kotlinorm.enums.KColumnType
import com.kotlinorm.enums.KColumnType.*
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verify the physical names shared by schema comparison and typed insert projections. */
class PhysicalColumnTypeTest {
    private fun DatabaseStatements.expect(type: KColumnType, expected: String, length: Int = 0, scale: Int = 0) {
        assertEquals(expected, getColumnType(type, length, scale), "${this::class.simpleName} $type($length,$scale)")
    }

    /** Scale must not leak into a character or binary width. */
    private fun DatabaseStatements.widths(vararg types: Pair<KColumnType, String>) {
        for ((type, name) in types) {
            expect(type, "$name(255)")
            expect(type, "$name(17)", 17, 3)
        }
    }

    @Test
    fun fixedAndVaryingWidthsUseTheirPhysicalNames() {
        val strings = arrayOf(CHAR to "CHAR", NCHAR to "CHAR", VARCHAR to "VARCHAR", NVARCHAR to "VARCHAR")
        val bytes = arrayOf(BINARY to "BINARY", VARBINARY to "VARBINARY")
        MysqlStatements.widths(*strings, *bytes)
        H2Statements.widths(*strings, *bytes, ENUM to "VARCHAR", SET to "VARCHAR")
        MssqlStatements.widths(CHAR to "CHAR", NCHAR to "NVARCHAR", *bytes)
        PostgresqlStatements.widths(CHAR to "CHAR", NCHAR to "CHAR", ENUM to "VARCHAR")
    }

    /** Check both sides of each size limit. Unicode storage on SQL Server halves the available width. */
    @Test
    fun varyingWidthLimitsAreInclusive() {
        for ((type, limit) in listOf(VARCHAR to 8000, NVARCHAR to 4000)) {
            MssqlStatements.expect(type, "$type($limit)", limit)
            MssqlStatements.expect(type, "$type(MAX)", limit + 1)
        }
        for (type in listOf(VARCHAR, NVARCHAR)) {
            PostgresqlStatements.expect(type, "TEXT")
            PostgresqlStatements.expect(type, "VARCHAR(10485760)", 10_485_760)
            PostgresqlStatements.expect(type, "TEXT", 10_485_761)
        }
    }

    /** MySQL integer widths are distinct from floating precision, which needs both arguments. */
    @Test
    fun mysqlNumericWidths() {
        val defaults = listOf(TINYINT to 4, SMALLINT to 6, MEDIUMINT to 9, INT to 11, SERIAL to 11, BIGINT to 20)
        for ((type, width) in defaults) {
            val name = if (type == SERIAL) "INT" else type.name
            MysqlStatements.expect(type, "$name($width)")
            MysqlStatements.expect(type, "$name(7)", 7)
        }
        for (type in listOf(FLOAT, DOUBLE)) {
            MysqlStatements.expect(type, type.name, 0, 2)
            MysqlStatements.expect(type, type.name, 11, 0)
            MysqlStatements.expect(type, "$type(11,2)", 11, 2)
        }
    }

    /** Precision alone is enough for exact numeric fields. Ignore scale when precision is absent. */
    @Test
    fun exactNumbersUseDialectDefaults() {
        for (type in listOf(DECIMAL, NUMERIC)) {
            MysqlStatements.expect(type, "$type(10,0)", 0, 4)
            MssqlStatements.expect(type, "$type(18,0)", 0, 4)
            H2Statements.expect(type, "NUMERIC", 0, 4)
            PostgresqlStatements.expect(type, type.name, 0, 4)
            for (dialect in listOf(MysqlStatements, MssqlStatements, PostgresqlStatements)) {
                dialect.expect(type, "$type(12,0)", 12, -1)
                dialect.expect(type, "$type(12,4)", 12, 4)
            }
            H2Statements.expect(type, "NUMERIC(12,4)", 12, 4)
        }
    }

    /** DM8 shares Oracle's storage types, including the difference between DECIMAL and NUMERIC. */
    @Test
    fun oracleFamilyWidthsAndPrecision() {
        for (dialect in listOf(OracleStatements, Dm8Statements)) {
            dialect.widths(CHAR to "CHAR", NCHAR to "NCHAR", VARCHAR to "VARCHAR2", NVARCHAR to "NVARCHAR2")
            for (type in listOf(BINARY, VARBINARY)) {
                dialect.expect(type, "RAW(2000)")
                dialect.expect(type, "RAW(64)", 64)
            }
            // Oracle INT uses a width while NUMERIC requires both positive components.
            dialect.expect(INT, "NUMBER(10)")
            dialect.expect(INT, "NUMBER(8)", 8)
            dialect.expect(DECIMAL, "NUMBER(10,0)")
            dialect.expect(DECIMAL, "NUMBER(12,0)", 12)
            dialect.expect(NUMERIC, "NUMERIC(10,0)", 0, 2)
            dialect.expect(NUMERIC, "NUMERIC(10,0)", 12)
            dialect.expect(NUMERIC, "NUMERIC(12,2)", 12, 2)
            dialect.expect(TIMESTAMP, "TIMESTAMP(9)", scale = 10)
        }
    }

    @Test
    fun floatingPrecisionUsesWidthRatherThanScale() {
        MssqlStatements.expect(FLOAT, "FLOAT")
        OracleStatements.expect(FLOAT, "BINARY_DOUBLE")
        PostgresqlStatements.expect(FLOAT, "DOUBLE PRECISION")
        for (dialect in listOf(MssqlStatements, OracleStatements, PostgresqlStatements)) {
            dialect.expect(FLOAT, "FLOAT(24)", 24, 3)
        }
    }

    /** Precision controls SQL Server's DATETIME2 selection and PostgreSQL's fractional limit. */
    @Test
    fun fractionalTimePrecision() {
        MssqlStatements.expect(DATETIME, "DATETIME")
        MssqlStatements.expect(DATETIME, "DATETIME2(3)", scale = 3)
        MssqlStatements.expect(TIME, "TIME(3)", scale = 3)
        for ((type, name) in listOf(TIME to "TIME", DATETIME to "TIMESTAMP", TIMESTAMP to "TIMESTAMP")) {
            H2Statements.expect(type, name)
            H2Statements.expect(type, "$name(3)", scale = 3)
            PostgresqlStatements.expect(type, "$name(0)", scale = -1)
            PostgresqlStatements.expect(type, "$name(6)", scale = 7)
        }
    }

    /** Width and scale must not change SQLite affinity, including for logical non-SQLite types. */
    @Test
    fun sqliteUsesStorageAffinities() {
        val groups = mapOf(
            "INTEGER" to listOf(BIT, TINYINT, SMALLINT, INT, MEDIUMINT, BIGINT, SERIAL, YEAR, SET),
            "REAL" to listOf(REAL, FLOAT, DOUBLE),
            "NUMERIC" to listOf(DECIMAL, NUMERIC),
            "TEXT" to listOf(CHAR, VARCHAR, TEXT, MEDIUMTEXT, LONGTEXT, DATE, TIME, DATETIME, TIMESTAMP,
                CLOB, JSON, ENUM, NVARCHAR, NCHAR, NCLOB, UUID, GEOMETRY, POINT, LINESTRING, XML),
            "BLOB" to listOf(BINARY, VARBINARY, LONGVARBINARY, BLOB, MEDIUMBLOB, LONGBLOB)
        )
        for ((name, types) in groups) {
            for (type in types) SqliteStatements.expect(type, name, 11, 3)
        }
    }
}
