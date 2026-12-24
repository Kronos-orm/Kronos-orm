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

package com.kotlinorm.orm.insert

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.database.SqlManager
import com.kotlinorm.database.physicalSqlType
import com.kotlinorm.enums.DBType
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSetOperator
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias

/**
 * For [[it.id], [it.id + 1]], project id and id + 1 from the same source in
 * two UNION ALL branches. Preserve duplicate rows and apply take/skip to the
 * original query rather than to the combined insert. No source rows leave SQL.
 */
internal fun SqlQuery.expandInsertRows(
    rows: List<List<SqlExpr>>,
    targets: List<Field>,
    dialect: DBType,
    attachSource: () -> SqlQuery = { this }
): SqlQuery {
    val alias = "kronos_insert_source"
    val columns = InsertSourceColumns(outputItems(), alias)
    val branches: List<SqlQuery> = rows.mapIndexed { index, row ->
        val source = SqlTable.Subquery(query = attachSource(), alias = SqlTableAlias(alias))
        // Bind only the current row's columns. Scalar subqueries own their own names.
        SqlQuery.Select(
            select = row.mapIndexed { position, value ->
                val expression = columns.rewriteExpr(value)
                SqlSelectItem.Expr(if (index == 0) expression.typeFirstBranch(dialect, targets[position]) else expression)
            },
            from = listOf(source)
        )
    }
    return branches.reduce { left, right ->
        SqlQuery.Set(left, SqlSetOperator.Union(SqlQuantifier.All), right)
    }
}

/**
 * H2 resolves the first pair of UNION operands before it sees the INSERT target.
 * CAST one placeholder per column so (?, ?) has a known type. PostgreSQL likewise
 * resolves (NULL, NULL) as text. Keep named parameters intact for normal JDBC binding.
 */
private fun SqlExpr.typeFirstBranch(dialect: DBType, target: Field): SqlExpr {
    val needsType = when (dialect) {
        DBType.H2 -> this is SqlExpr.Parameter || this === SqlExpr.NullLiteral
        DBType.Postgres -> this === SqlExpr.NullLiteral
        else -> false
    }
    if (!needsType) return this
    val statements = SqlManager.statementsOf(dialect)
    return SqlExpr.Cast(this, target.physicalSqlType(statements::getColumnType))
}

/** A set query exposes the output labels of its first branch. */
private fun SqlQuery.outputItems(): List<SqlSelectItem> = when (this) {
    is SqlQuery.Select -> select
    is SqlQuery.Set -> left.outputItems()
    is SqlQuery.With -> query.outputItems()
    is SqlQuery.Values -> error("INSERT SELECT row mapping requires a named source projection.")
}

/**
 * Entity properties use physical names such as user_id. Generated projection members use
 * the output label userId instead. Both resolve to the same derived table column.
 */
private class InsertSourceColumns(items: List<SqlSelectItem>, private val alias: String) : SqlNodeRewriter {
    private val includesAll = items.any { it is SqlSelectItem.Asterisk }
    private val labels = buildMap {
        for (item in items.filterIsInstance<SqlSelectItem.Expr>()) {
            val physical = (item.expr as? SqlExpr.Column)?.columnName
            val label = item.alias ?: physical ?: continue
            // Output names take precedence over an unrelated column with the same physical name.
            if (physical != null && physical !in this) put(physical, label)
            item.metadata?.outputName?.let { put(it, label) }
            put(label, label)
        }
    }

    override fun rewriteQuery(query: SqlQuery): SqlQuery = query

    override fun rewriteExpr(expr: SqlExpr): SqlExpr {
        if (expr !is SqlExpr.Column) return super.rewriteExpr(expr)
        val exposed = labels[expr.columnName] ?: expr.columnName.takeIf { includesAll }
        val label = requireNotNull(exposed) {
            "Insert mapping references an unselected source column: ${expr.columnName}"
        }
        return SqlExpr.Column(tableName = alias, columnName = label)
    }
}
