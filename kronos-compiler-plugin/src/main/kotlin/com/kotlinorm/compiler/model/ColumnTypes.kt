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

package com.kotlinorm.compiler.model

/**
 * Infer the default SQL type when @ColumnType is absent. Source metadata and
 * backend-only properties must use the same mapping, including portable aliases.
 */
internal fun columnTypeForClassifier(classifier: String?): String = when (classifier) {
    "kotlin.Boolean" -> "BIT"
    "kotlin.Byte" -> "TINYINT"
    "kotlin.Short" -> "SMALLINT"
    "kotlin.Int" -> "INT"
    "kotlin.Long" -> "BIGINT"
    "kotlin.Float" -> "FLOAT"
    "kotlin.Double" -> "DOUBLE"
    "java.math.BigDecimal" -> "DECIMAL"
    "kotlin.Char" -> "CHAR"
    "kotlin.String" -> "VARCHAR"
    // Portable and JVM temporal types share the same SQL storage.
    "java.util.Date", "java.sql.Date", "java.time.LocalDate", "kotlinx.datetime.LocalDate" -> "DATE"
    "java.time.LocalTime", "kotlinx.datetime.LocalTime" -> "TIME"
    "java.time.LocalDateTime", "kotlinx.datetime.LocalDateTime" -> "DATETIME"
    "java.sql.Timestamp", "kotlin.time.Instant", "kotlinx.datetime.Instant" -> "TIMESTAMP"
    "kotlin.ByteArray" -> "BLOB"
    else -> "VARCHAR"
}
