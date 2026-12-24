/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.syntax.render

import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.SqlNode
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlBuiltinFunction
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.order.SqlNullsOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.validate.SqlDialectValidator
import com.kotlinorm.syntax.validate.SqlValidationDiagnostic
import com.kotlinorm.syntax.validate.SqlValidationException
import com.kotlinorm.syntax.validate.SqlValidationSeverity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RenderedSqlContextTest {
    @Test
    fun collectsNamedParametersInSqlOrderAndBindsValues() {
        val where = SqlExpr.Binary(
            SqlExpr.Binary(col("id"), SqlBinaryOperator.Equal, named("id")),
            SqlBinaryOperator.And,
            SqlExpr.Binary(col("name"), SqlBinaryOperator.Equal, named("name"))
        )
        val query = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(named("id"))),
            from = listOf(table("user")),
            where = where
        )

        val rendered = query.toRenderedSql(
            SqlRenderContext()
                .bind("id", 1)
                .bindAll(mapOf("name" to "Ada"))
        )

        assertEquals("""SELECT :id FROM "user" WHERE "id" = :id AND "name" = :name""", rendered.sql)
        assertEquals(listOf("id", "id", "name"), rendered.parameterNames)
        assertEquals(mapOf("id" to 1, "name" to "Ada"), rendered.parameters)
        assertEquals(listOf(1, 1, "Ada"), rendered.orderedParameters)
        assertEquals(true, rendered.parameterLayoutComplete)
    }

    @Test
    fun ignoresParameterLikeTextInsideStringAndQuotedIdentifier() {
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(str(":literal")),
                SqlSelectItem.Expr(SqlExpr.Column(columnName = ":quoted")),
                SqlSelectItem.Expr(named("actual"))
            )
        )

        val rendered = query.toRenderedSql(SqlRenderContext(parameterValues = mapOf("actual" to 7)))

        assertEquals("""SELECT ':literal', ":quoted", :actual""", rendered.sql)
        assertEquals(listOf("actual"), rendered.parameterNames)
        assertEquals(mapOf("actual" to 7), rendered.parameters)
    }

    @Test
    fun strictBindingReportsMissingParameters() {
        val error = assertFailsWith<UnboundSqlParameterException> {
            named("missing").toRenderedSql(SqlRenderContext(strictParameterBinding = true))
        }

        assertEquals(listOf("missing"), error.parameterNames)
    }

    @Test
    fun supplementsAstParameterNamesWithUnsafeRawParametersForCompatibility() {
        val where = SqlExpr.Binary(
            named("id"),
            SqlBinaryOperator.Equal,
            SqlExpr.UnsafeRaw("coalesce(:fallback, 0)")
        )

        val rendered = where.toRenderedSql(
            SqlRenderContext(parameterValues = mapOf("id" to 1, "fallback" to 2))
        )

        assertEquals(":id = coalesce(:fallback, 0)", rendered.sql)
        assertEquals(listOf("id", "fallback"), rendered.parameterNames)
        assertEquals(listOf(1, 2), rendered.orderedParameters)
        assertEquals(false, rendered.parameterLayoutComplete)
    }

    @Test
    fun rendersPlannerBatchAndRejectsMultiStatementSingleRender() {
        val first = SqlDmlStatement.Update(
            table = table("user"),
            setPairs = listOf(set("name", named("name"))),
            where = col("id").eq(named("id"))
        )
        val second = SqlDmlStatement.Delete(
            table = table("user_audit"),
            where = col("user_id").eq(named("id"))
        )
        val planner = SqlDialectPlanner { _, _ -> SqlPlan(listOf(first, second)) }
        val context = SqlRenderContext(
            planner = planner,
            parameterValues = mapOf("name" to "Ada", "id" to 1)
        )

        val error = assertFailsWith<MultiStatementSqlPlanException> {
            first.toRenderedSql(context)
        }
        val batch = first.toRenderedSqlBatch(context)

        assertEquals(2, error.statementCount)
        assertEquals("""UPDATE "user" SET "name" = :name WHERE "id" = :id""", batch.statements[0].sql)
        assertEquals("""DELETE FROM "user_audit" WHERE "user_id" = :id""", batch.statements[1].sql)
        assertEquals(listOf("name", "id"), batch.statements[0].parameterNames)
        assertEquals(listOf("id"), batch.statements[1].parameterNames)
    }

    /**
     * Positional placeholders do not advance named occurrence indexes. A raw fragment
     * may repeat an AST name as well as add a new one, both of which must be retained.
     */
    @Test
    fun collectsMixedOccurrencesDuringOneWalk() {
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.Parameter(SqlParameter.Positional(1))),
                SqlSelectItem.Expr(named("ids")),
                SqlSelectItem.Expr(named("ids").copy(expandAsList = true)),
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw("coalesce(:ids, :fallback)"))
            )
        )
        val rendered = query.toRenderedSql(SqlRenderContext(parameterValues = mapOf("ids" to 1, "fallback" to 2)))
        assertEquals(listOf("ids", "ids", "ids", "fallback"), rendered.parameterNames)
        assertEquals(listOf(1, 1, 1, 2), rendered.orderedParameters)
        assertEquals(setOf(1), rendered.listParameterOccurrences)
    }

    /** Validate the complete key set before any user map reads and read each distinct key only once. */
    @Test
    fun bindsRepeatedNamesOnceAfterStrictValidationAcrossRawAndStructuredSources() {
        val reads = mutableListOf<String>()
        val supplied = mapOf<String, Any?>("id" to null, "other" to 7)
        val tracking = object : Map<String, Any?> by supplied {
            override fun get(key: String): Any? {
                reads.add(key)
                return supplied[key]
            }
        }
        val context = SqlRenderContext(parameterValues = tracking, strictParameterBinding = true)
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw(":other /* :comment */")),
                SqlSelectItem.Expr(named("id")),
                SqlSelectItem.Expr(named("other"))
            )
        )
        // A failed bind must not read any of the existing values.
        val error = assertFailsWith<UnboundSqlParameterException> {
            query.copy(where = named("missing")).toRenderedSql(context)
        }
        assertEquals(listOf("missing"), error.parameterNames)
        assertEquals(emptyList<String>(), reads)
        val output = query.toRenderedSql(context)
        assertEquals(listOf("other", "id"), reads)
        assertEquals(listOf("other", "id", "other"), output.parameterNames)
        assertEquals(listOf<Any?>(7, null, 7), output.orderedParameters)
    }

    /** Per-statement ownership keeps slot counters, collision suffixes and expansions out of sibling plans. */
    @Test
    fun batchLayoutStartsFreshForEachStatement() {
        val slot = SqlParameter.SlotRef("batch", 0)
        val shared = SqlExpr.Parameter(slot)
        val original = slot.renderedBoundName(0)
        val first = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(shared.copy(expandAsList = true)),
                SqlSelectItem.Expr(shared),
                SqlSelectItem.Expr(named(original))
            )
        )
        val second = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(shared)))
        val context = SqlRenderContext(planner = SqlDialectPlanner { _, _ -> SqlPlan(listOf(first, second)) })
        val statements = first.toRenderedSqlBatch(context).statements
        assertEquals(listOf("${original}_1", slot.renderedBoundName(1), original), statements.first().parameterNames)
        assertEquals(setOf(0), statements.first().listParameterOccurrences)
        assertEquals(listOf(original), statements.last().parameterNames)
        assertEquals(emptySet<Int>(), statements.last().listParameterOccurrences)
        assertEquals(0, statements.last().slotOccurrences.single().occurrenceIndex)
    }

    @Test
    fun strictBindingSeparatesNullFromRepeatedMissingKeys() {
        val query = SqlQuery.Select(
            select = listOf("z", "provided", "z", "a").map { SqlSelectItem.Expr(named(it)) }
        )
        val context = SqlRenderContext(parameterValues = mapOf("provided" to null), strictParameterBinding = true)
        val error = assertFailsWith<UnboundSqlParameterException> { query.toRenderedSql(context) }
        assertEquals(listOf("z", "a"), error.parameterNames)
    }

    @Test
    fun assignsUniqueRenderedNamesToRepeatedCompiledSlotOccurrences() {
        val slot = SqlParameter.SlotRef("compiled_site_1", 0)
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.Parameter(slot)),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot))
            )
        )

        val rendered = query.toRenderedSql()

        assertEquals(
            "SELECT :__kronos_bound_15_compiled_site_1_0_0, :__kronos_bound_15_compiled_site_1_0_1",
            rendered.sql
        )
        assertEquals(
            listOf("__kronos_bound_15_compiled_site_1_0_0", "__kronos_bound_15_compiled_site_1_0_1"),
            rendered.parameterNames
        )
        assertEquals(
            listOf(
                RenderedSqlSlotOccurrence("__kronos_bound_15_compiled_site_1_0_0", slot, 0),
                RenderedSqlSlotOccurrence("__kronos_bound_15_compiled_site_1_0_1", slot, 1)
            ),
            rendered.slotOccurrences
        )
        assertEquals(emptyMap(), rendered.parameters)
        assertEquals(true, rendered.parameterLayoutComplete)
    }

    @Test
    fun avoidsCollisionsBetweenCompiledSlotsAndUserNamedParameters() {
        val slot = SqlParameter.SlotRef("compiled_site_2", 1)
        val collisionName = "__kronos_bound_15_compiled_site_2_1_0"
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.Parameter(slot)),
                SqlSelectItem.Expr(named(collisionName))
            )
        )

        val rendered = query.toRenderedSql(SqlRenderContext(parameterValues = mapOf(collisionName to 7)))

        assertEquals(
            "SELECT :__kronos_bound_15_compiled_site_2_1_0_1, :$collisionName",
            rendered.sql
        )
        assertEquals(collisionName, rendered.parameterNames.last())
        assertEquals(mapOf(collisionName to 7), rendered.parameters)
        assertEquals(collisionName, rendered.slotOccurrences.single().parameterName.substringBeforeLast('_'))
    }

    @Test
    fun preservesListExpansionForCompiledSlots() {
        val slot = SqlParameter.SlotRef("compiled_site_3", 0)
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(named("prefix")),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot, expandAsList = true))
            )
        )

        val rendered = query.toRenderedSql(SqlRenderContext(parameterValues = mapOf("prefix" to 1)))

        assertEquals(setOf(1), rendered.listParameterOccurrences)
        assertEquals(listOf("prefix", "__kronos_bound_15_compiled_site_3_0_0"), rendered.parameterNames)
        assertEquals(mapOf("prefix" to 1), rendered.parameters)
        assertEquals(0, rendered.slotOccurrences.single().occurrenceIndex)
    }

    /** Raw references must not consume the expansion of a later structured parameter. */
    @Test
    fun preservesRawOrderAndSuffixesAcrossScalarAndListOccurrences() {
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw(":ids::integer /* :ignored */")),
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw("coalesce(:id@1, ':quoted')")),
                SqlSelectItem.Expr(named("ids").copy(expandAsList = true)),
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw(":{fallback} + &delta -- :ignored\n"))
            )
        )
        val values = mapOf("ids" to 1, "id@1" to 2, "fallback" to 3, "delta" to 4)
        val result = query.toRenderedSql(SqlRenderContext(parameterValues = values, strictParameterBinding = true))
        assertEquals(listOf("ids", "id@1", "ids", "fallback", "delta"), result.parameterNames)
        assertEquals(listOf(1, 2, 1, 3, 4), result.orderedParameters)
        assertEquals(setOf(2), result.listParameterOccurrences)
        assertEquals(false, result.parameterLayoutComplete)
    }

    /** Make an ordinary raw name, a structured name and a slot collide even after one suffix. */
    @Test
    fun separatesMixedUserNamesFromRepeatedSlotsOnPreparedRerender() {
        val slot = SqlParameter.SlotRef("mixed", 1)
        val user = slot.renderedBoundName(0)
        val suffix = "${user}_1"
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.UnsafeRaw(":$user::int")),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot, expandAsList = true)),
                SqlSelectItem.Expr(named(suffix)),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot))
            )
        )
        val context = SqlRenderContext(parameterValues = mapOf(user to 8, suffix to 9), strictParameterBinding = true)
        val result = query.toRenderedSql(context)
        val names = listOf(user, "${user}_2", suffix, slot.renderedBoundName(1))
        assertEquals(names, result.parameterNames)
        assertEquals("SELECT :$user::int, :${names[1]}, :$suffix, :${names[3]}", result.sql)
        assertEquals(setOf(1), result.listParameterOccurrences)
        assertEquals(listOf(0, 1), result.slotOccurrences.map { it.occurrenceIndex })

        // Core supplies only ordinary bindings when a prepared query is rendered again.
        val wrapped = SqlQuery.Select(select = listOf(SqlSelectItem.Expr(SqlExpr.Subquery(query))))
        val next = wrapped.toRenderedSql(context.copy(parameterValues = result.parameters))
        assertEquals(result.slotOccurrences, next.slotOccurrences)
        assertEquals(names, next.parameterNames)
        assertEquals(context.parameterValues, next.parameters)
    }

    /** Dialect emulation references a prepared value twice without consuming the next slot. */
    @Test
    fun repeatedBooleanSqlRetainsOnlyOneBindingPerSourceUse() {
        val slot = SqlParameter.SlotRef("bool", 0)
        val condition = col("id").eq(SqlExpr.Parameter(slot))
        val query = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(condition), SqlSelectItem.Expr(SqlExpr.Parameter(slot)))
        )
        for (dialect in listOf(SqlDialect.Oracle, SqlDialect.SqlServer)) {
            val result = query.toRenderedSql(SqlRenderContext(dialect))
            assertEquals(listOf(slot.renderedBoundName(0), slot.renderedBoundName(0), slot.renderedBoundName(1)),
                result.parameterNames)
            assertEquals(listOf(0, 1), result.slotOccurrences.map { it.occurrenceIndex })
            assertEquals(SqlRenderedParameterScanner.collectNamedParameters(result.sql), result.parameterNames)
        }
    }

    /**
     * Both input positions deliberately use the same cached node. RIGHT duplicates only
     * the second argument in SUBSTR(source, -length, length), never the source binding.
     */
    @Test
    fun repeatedDialectOperandRetainsItsOwnIndexForIdenticalSourceNodes() {
        val slot = SqlParameter.SlotRef("right", 0)
        val shared = SqlExpr.Parameter(slot)
        val function = SqlExpr.Function(
            name = SqlIdentifier.of("RIGHT"),
            args = listOf(shared, shared),
            builtinFunction = SqlBuiltinFunction.Right
        )
        for (dialect in listOf(SqlDialect.SQLite, SqlDialect.Oracle)) {
            val result = function.toRenderedSql(SqlRenderContext(dialect))
            val first = slot.renderedBoundName(0)
            val second = slot.renderedBoundName(1)
            assertEquals(listOf(first, second, second), result.parameterNames)
            assertEquals(listOf(0, 1), result.slotOccurrences.map { it.occurrenceIndex })
            assertEquals(SqlRenderedParameterScanner.collectNamedParameters(result.sql), result.parameterNames)
        }
    }

    /** A custom renderer emits one base token per occurrence and no slot metadata. */
    @Test
    fun untrackedRendererUsesFinalOrderAndPerOccurrenceExpansion() {
        val slot = SqlParameter.SlotRef("untracked", 0)
        val query = SqlQuery.Select(
            select = listOf(
                SqlSelectItem.Expr(SqlExpr.Parameter(slot)),
                SqlSelectItem.Expr(SqlExpr.Parameter(slot, expandAsList = true))
            )
        )
        val result = renderedSql(query.toSql(), SqlRenderContext(), query)
        assertEquals(listOf(slot.renderedBoundName(0), slot.renderedBoundName(1)), result.parameterNames)
        assertEquals(setOf(1), result.listParameterOccurrences)
        assertEquals(SqlRenderedParameterScanner.collectNamedParameters(result.sql), result.parameterNames)
        assertEquals(false, result.parameterLayoutComplete)
    }

    /** NULLS LAST duplicates the ordering expression, including a renamed placeholder. */
    @Test
    fun nullRankReplaysRenamedSlotWithoutBorrowingARawBinding() {
        val slot = SqlParameter.SlotRef("rank", 0)
        val user = slot.renderedBoundName(0)
        val query = SqlQuery.Select(
            select = listOf(SqlSelectItem.Expr(SqlExpr.UnsafeRaw(":$user"))),
            orderBy = listOf(SqlOrderingItem(SqlExpr.Parameter(slot), nullsOrdering = SqlNullsOrdering.Last))
        )
        for (dialect in listOf(SqlDialect.MySql, SqlDialect.SqlServer)) {
            val result = query.toRenderedSql(SqlRenderContext(dialect, mapOf(user to 1)))
            val renamed = result.slotOccurrences.single().parameterName
            assertEquals("${user}_1", renamed)
            assertEquals(listOf(user, renamed, renamed), result.parameterNames)
            assertEquals(SqlRenderedParameterScanner.collectNamedParameters(result.sql), result.parameterNames)
        }
    }

    @Test
    fun qualifiedColumnsKeepPartBoundariesAndEscapeEmbeddedQuotes() {
        val column = SqlExpr.Column(
            columnName = "value",
            qualifier = SqlIdentifier.of("a.b", "tbl"),
            identifier = SqlIdentifier.of("a]b", "value")
        )
        assertEquals("[a.b].[tbl].[a]]b].[value]", column.toSql(SqlDialect.SqlServer))
        assertEquals("\"a.b\".\"tbl\".\"a]b\".\"value\"", column.toSql())
    }

    /**
     * Even an invalid single-render request must validate the entire plan before throwing
     * a cardinality error. Planner diagnostics precede validator errors in statement order.
     */
    @Test
    fun multiStatementValidationRetainsErrorOrder() {
        val first = SqlQuery.Select()
        val second = SqlQuery.Select(from = listOf(table("orders")))
        val planner = SqlDialectPlanner { _, _ ->
            SqlPlan(listOf(first, second), listOf(errorDiagnostic("plan")))
        }
        val validator = object : SqlDialectValidator {
            override fun validate(node: SqlNode, dialect: SqlDialect): List<SqlValidationDiagnostic> =
                listOf(errorDiagnostic(if (node === first) "first" else "second"))
        }
        val context = SqlRenderContext(planner = planner, validator = validator)
        val error = assertFailsWith<SqlValidationException> { first.toRenderedSql(context) }
        assertEquals(listOf("plan", "first", "second"), error.diagnostics.map { it.code })
    }

    private fun errorDiagnostic(code: String) = SqlValidationDiagnostic(code, code, SqlValidationSeverity.Error)
}
