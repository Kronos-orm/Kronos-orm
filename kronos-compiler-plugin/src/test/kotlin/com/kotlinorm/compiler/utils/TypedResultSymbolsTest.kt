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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TypedResultSymbolsTest {
    @Test
    fun recognizesTerminalsAndInheritedOverrides() {
        for (path in listOf(
            "beans.dsl.KSelectable.first",
            "beans.task.KronosQueryTask.firstOrNull",
            "database.SqlExecutor.queryList",
            "database.SqlExecutor.queryOne",
            "database.SqlExecutor.queryOneOrNull",
            "orm.join.JoinedSelectQuery.firstOrNull",
            "orm.select.SelectClause.toList",
            "orm.union.UnionClause.first",
            "orm.pagination.TotalPageQuery.toList",
            "orm.pagination.CursorPageQuery.toList",
            "orm.pagination.OffsetPageQuery.first",
        )) {
            val id = FqName("com.kotlinorm.$path")
            assertTrue(id.shortName().mayBeTypedResultCall(), path)
            assertTrue(id.isTypedResultCall(), path)
        }
    }

    @Test
    fun ignoresLookalikesInTheSameNamespaceAndUnsupportedOwnerMethodPairs() {
        for (path in listOf(
            "orm.select.CustomClause.toList",
            "orm.select.SelectClause.queryOne",
            "orm.pagination.TotalPageQuery.first",
            "orm.pagination.CursorPageQuery.firstOrNull",
            "beans.logging.KLogMessageBuilder.toList",
        )) {
            assertFalse(FqName("com.kotlinorm.$path").isTypedResultCall(), path)
        }
    }

    /** A runtime KType has no static identity, even when a terminal also supplies T. */
    @Test
    fun dynamicTargetNeverRegistersTheReifiedDefault() {
        val target = resolveQueryTarget<String, String>(
            terminal = Name.identifier(FirstOrNullFunctionName),
            explicit = "runtimeType()",
            typeOfTarget = { null },
            resultArgument = { error("A dynamic target must not consult T") },
            nullable = { error("An explicit target owns its nullability") },
        )
        assertNull(target)
    }

    /**
     * A constructor has no inferred result parameter. For a terminal, apply
     * implicit nullability only when the caller omitted the target entirely.
     */
    @Test
    fun explicitResultAndDefaultNullabilityStayIndependent() {
        fun target(name: Name?, explicit: String?) = resolveQueryTarget(
            terminal = name,
            explicit = explicit,
            typeOfTarget = { it },
            resultArgument = { "User" },
            nullable = { "$it?" },
        )

        // In both compiler stages an explicit non-null type must remain non-null.
        val firstOrNull = Name.identifier(FirstOrNullFunctionName)
        assertEquals("User", target(firstOrNull, "User"))
        assertEquals("User?", target(firstOrNull, null))
        assertEquals("User", target(Name.identifier(FirstFunctionName), null))
        assertEquals("User?", target(null, "User?"))
        assertNull(target(null, null))
    }
}
