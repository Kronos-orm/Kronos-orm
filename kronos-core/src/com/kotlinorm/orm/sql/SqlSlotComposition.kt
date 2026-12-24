package com.kotlinorm.orm.sql

import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.statement.SqlQuery

/** Preserve the cached node by identity unless this scope already uses one of its ids. */
internal fun SqlSlotBindings.importExpression(expression: SqlExpr, source: SqlSlotBindings?): SqlExpr =
    slotRewriter(source)?.rewriteExpr(expression) ?: expression

/** Keep each nested query's values attached to its own AST even when SQL order changes. */
internal fun SqlSlotBindings.importQuery(query: SqlQuery, source: SqlSlotBindings?): SqlQuery =
    slotRewriter(source)?.rewriteQuery(query) ?: query

/** Rewrite original ids in a single pass. An id assigned here may itself be another source id. */
private fun SqlSlotBindings.slotRewriter(source: SqlSlotBindings?): SqlNodeRewriter? {
    if (source == null || source.isEmpty) return null
    val changes = importSlots(source)
    if (changes.isEmpty()) return null
    return object : SqlNodeRewriter {
        override fun rewriteExpr(expr: SqlExpr): SqlExpr {
            if (expr !is SqlExpr.Parameter) return super.rewriteExpr(expr)
            val slot = expr.parameter as? SqlParameter.SlotRef ?: return expr
            val replacement = changes[slot] ?: return expr
            return expr.copy(parameter = replacement)
        }
    }
}
