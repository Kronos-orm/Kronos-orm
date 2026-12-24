/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.orm.join

import com.kotlinorm.orm.sql.importExpression
import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSelect
import com.kotlinorm.beans.dsl.KTableForSort
import com.kotlinorm.beans.parser.NoneDataSourceWrapper
import com.kotlinorm.enums.DBType
import com.kotlinorm.enums.PrimaryKeyType
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.orm.sql.renameNamedParameters
import com.kotlinorm.orm.sql.toSqlParameterEq
import com.kotlinorm.orm.select.SelectQueryCache
import com.kotlinorm.orm.select.countProjection
import com.kotlinorm.orm.select.hasSimpleIdentifiers
import com.kotlinorm.orm.select.orderingItem
import com.kotlinorm.orm.select.physicalTable
import com.kotlinorm.orm.select.singleGroup
import com.kotlinorm.syntax.SqlIdentifier
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.expr.SqlInRightOperand
import com.kotlinorm.syntax.expr.SqlParameter
import com.kotlinorm.syntax.group.SqlGroup
import com.kotlinorm.syntax.group.SqlGroupingItem
import com.kotlinorm.syntax.inspect.SqlNodeRewriter
import com.kotlinorm.syntax.inspect.SqlNodeWalker
import com.kotlinorm.syntax.limit.SqlLimit
import com.kotlinorm.syntax.order.SqlOrdering
import com.kotlinorm.syntax.order.SqlOrderingItem
import com.kotlinorm.syntax.quantifier.SqlQuantifier
import com.kotlinorm.syntax.statement.SqlQuery
import com.kotlinorm.syntax.statement.SqlSelectItem
import com.kotlinorm.syntax.statement.SqlSelectItemAliasMetadata
import com.kotlinorm.syntax.statement.SqlSelectItemSource
import com.kotlinorm.syntax.statement.SqlSelectItemSourceScope
import com.kotlinorm.syntax.table.SqlJoinCondition
import com.kotlinorm.syntax.table.SqlJoinType
import com.kotlinorm.syntax.table.SqlTable
import com.kotlinorm.syntax.table.SqlTableAlias
import com.kotlinorm.utils.databaseBooleanLiteral
import com.kotlinorm.utils.execute
import kotlin.concurrent.Volatile

internal class JoinedSelectPlanner(
    private val context: JoinedSelectContext<*, *, *>
) {
    fun plan(dataSource: KronosDataSourceWrapper): SqlQueryPlan = plan(dataSource, totalCount = false)

    fun planTotalCount(dataSource: KronosDataSourceWrapper): SqlQueryPlan = plan(dataSource, totalCount = true)

    /**
     * Collect all clauses against one snapshot of user bindings. Materializing
     * derived tables can reserve new names, so build SELECT before FROM, then
     * WHERE and ORDER BY. A count omits limits, locks and ordering.
     */
    private fun plan(dataSource: KronosDataSourceWrapper, totalCount: Boolean): SqlQueryPlan {
        val planSlots = context.compiledSqlSlots.detachedCopy()
        val parameters = linkedMapOf<String, Any?>()
        parameters.putAll(context.parameterValues)
        parameters.putAll(context.patchValues)
        val parameterFields = linkedMapOf<String, Field>()
        parameterFields.putAll(context.parameterFields)
        val parameterCounter = mutableMapOf<String, Int>()
        val selectItems = selectItems(planSlots, dataSource, parameters, parameterCounter, parameterFields, totalCount)
        val sources = FromPlanner(planSlots, dataSource, parameters, parameterCounter, parameterFields)
        val from = sources.table(context.state.current)
        // CROSS JOIN cannot have ON, so add its filters to WHERE after all leaves are bound.
        val where = where(dataSource, parameters, parameterFields, sources.crossJoinFilters.orEmpty())
        val having = context.having
            ?.rewriteRuntimeQualifiers()
        val limit = context.limit.takeUnless { totalCount }
        val orderBy = if (totalCount) {
            emptyList()
        } else {
            sqlServerPageOrderItems(dataSource, limit)
                ?: orderItems(planSlots, selectItems, dataSource, parameters, parameterCounter, parameterFields)
        }
        val query = SelectQueryCache.assemble(
            explicit = !context.selectAll,
            quantifier = if (context.distinct) SqlQuantifier.Distinct else null,
            select = selectItems,
            from = from,
            where = where,
            groupBy = context.groupByFields.takeIf { it.isNotEmpty() }?.let { fields ->
                if (fields.size == 1) singleGroup(fields.first().toSyntaxExpr())
                else SqlGroup(items = fields.map { field -> SqlGroupingItem.Expr(field.toSyntaxExpr()) })
            },
            having = having,
            orderBy = orderBy,
            limit = limit,
            lock = context.lock.takeUnless { totalCount }
        )
        // Only the renderer-approved detached list can outlive this query. Avoid writes
        // entirely on a warm four-thread JOIN, even when each thread owns its builder.
        if (query.select !== recentColumns && SelectQueryCache.owns(query) &&
            context.projectionItems.isNotEmpty() &&
            context.projectionItems.all { it is KTableForSelect.ProjectionItem.FieldItem }
        ) {
            recentColumns = query.select
        }
        return orderedPlan(query, parameters, parameterFields, planSlots)
    }

    /**
     * A projected or nested query may bind parameters out of SQL order. Walk
     * the finished tree once to drop unused bindings and order both maps by
     * first occurrence without constructing intermediate parameter lists.
     */
    private fun orderedPlan(
        query: SqlQuery.Select,
        parameters: Map<String, Any?>,
        parameterFields: Map<String, Field>,
        compiledSqlSlots: com.kotlinorm.beans.dsl.SqlSlotBindings
    ): SqlQueryPlan {
        if (parameters.isEmpty()) return SqlQueryPlan(
            query,
            emptyMap(),
            compiledSqlSlots = compiledSqlSlots.takeUnless { it.isEmpty }
        )
        val values = linkedMapOf<String, Any?>()
        val fields = linkedMapOf<String, Field>()
        SqlNodeWalker.walk(query) { node ->
            if (node is SqlExpr.Parameter) {
                val name = (node.parameter as? SqlParameter.Named)?.name ?: return@walk
                // A previously inserted null still reserves a name.
                if (name in parameters && name !in values) {
                    values[name] = parameters.getValue(name)
                    parameterFields[name]?.let { fields[name] = it }
                }
            }
        }
        return SqlQueryPlan(query, values, fields, compiledSqlSlots.takeUnless { it.isEmpty })
    }

    /**
     * A constructor JOIN often projects five physical columns from two tables with
     * overlapping names. Resolve the runtime aliases once for this uninterrupted set of
     * simple fields. A correlated query, routed database, or hidden cursor column still
     * needs the general planner to apply the current binding and identifier boundaries.
     */
    private fun physicalColumns(): List<SqlSelectItem>? {
        val current = context.projectionItems
        if (current.isEmpty() || context.needsDerivedBinding || context.cursorOnlySelectFields.isNotEmpty()) {
            return null
        }
        var matching = recentColumns?.takeIf { it.size == current.size }
        for (index in current.indices) {
            val field = current[index] as? KTableForSelect.ProjectionItem.FieldItem ?: return null
            val column = field.expr ?: return null
            if (!field.field.isColumn || field.outputName == null || !column.hasSimpleIdentifiers()) return null
            // Continue validating the remaining fields after a miss. No node or list is
            // allocated until every source and label is known to be safe for this path.
            val item = matching?.get(index) as? SqlSelectItem.Expr
            if (item == null || item.alias != field.outputName || item.expr != column ||
                item.metadata?.userReferenceable != true
            ) matching = null
        }
        if (context.runtimeQualifierReplacements().isNotEmpty()) return null
        return matching ?: current.map { projection ->
            val field = projection as KTableForSelect.ProjectionItem.FieldItem
            field.field.toSyntaxSelectItem(field.outputName, field.expr)
        }
    }

    private fun selectItems(
        planSlots: com.kotlinorm.beans.dsl.SqlSlotBindings,
        dataSource: KronosDataSourceWrapper,
        parameters: MutableMap<String, Any?>,
        parameterCounter: MutableMap<String, Int>,
        parameterFields: MutableMap<String, Field>,
        totalCount: Boolean
    ): List<SqlSelectItem> {
        if (
            totalCount && !context.distinct &&
            (context.selectAll || context.projectionItems.all { it is KTableForSelect.ProjectionItem.FieldItem })
        ) {
            return countProjection
        }
        if (!context.selectAll) physicalColumns()?.let { return it }
        val visible = if (context.selectAll) {
            context.defaultSelectFields.map { field ->
                field.toSyntaxSelectItem(exprOverride = field.toSyntaxExpr(context.root))
            }
        } else {
            context.projectionItems.mapNotNull { projection ->
                when (projection) {
                    is KTableForSelect.ProjectionItem.FieldItem ->
                        projection.field
                            .takeIf(Field::isColumn)
                            ?.toSyntaxSelectItem(
                                projection.outputName,
                                projection.expr
                                    ?.rewriteRuntimeQualifiers()
                                    ?.bindDerivedConditionColumns()
                            )
                    is KTableForSelect.ProjectionItem.SelectItemValue ->
                        projection.item.rewriteRuntimeQualifiers()
                    is KTableForSelect.ProjectionItem.ScalarSubqueryValue -> {
                        val query = projection.query.materializeSqlQuery(
                            parameters,
                            parameterCounter,
                            dataSource,
                            parameterFields,
                            planSlots
                        ).let(projection.terminal::applyTo)
                        val expr = SqlExpr.Subquery(query)
                        SqlSelectItem.Expr(
                            expr = expr,
                            alias = projection.alias,
                            metadata = SqlSelectItemAliasMetadata(
                                outputName = projection.alias,
                                expression = expr,
                                scope = SqlSelectItemSourceScope.Selected
                            )
                        )
                    }
                }
            }
        }
        if (totalCount || context.cursorOnlySelectFields.isEmpty()) return visible
        return visible + context.cursorOnlySelectFields.map { (field, alias) ->
            field.toCursorSelectItem(alias)
        }
    }

    /**
     * One set of mutable bindings per FROM traversal. Keep the recursive dispatch
     * small and separate from the leaf and ON planners. No state survives a render.
     */
    private inner class FromPlanner(
        private val planSlots: com.kotlinorm.beans.dsl.SqlSlotBindings,
        private val dataSource: KronosDataSourceWrapper,
        private val parameters: MutableMap<String, Any?>,
        private val parameterCounter: MutableMap<String, Int>,
        private val parameterFields: MutableMap<String, Field>
    ) {
        var crossJoinFilters: MutableList<SqlExpr>? = null
            private set

        fun table(node: FromSourceNode): SqlTable = when (node) {
            is FromSourceNode.Leaf -> leafTable(node.source)
            is FromSourceNode.Join -> join(node)
        }

        /**
         * Bind the parent ON before either child so nested parameters retain
         * their original suffixes. Only CROSS JOIN forwards a logical-delete
         * predicate to WHERE, preserving null-extension on outer joins.
         */
        private fun join(node: FromSourceNode.Join): SqlTable.Join {
            val deletion = logicDeleteExpression(node.right.rootLeaf(), dataSource)
            val condition = node.condition?.let {
                bindJoinCondition(it, parameters, parameterFields, planSlots)
            }
            val cross = node.joinType == SqlJoinType.Cross
            if (cross && deletion != null) {
                val filters = crossJoinFilters ?: mutableListOf<SqlExpr>().also { crossJoinFilters = it }
                filters += deletion
            }
            // Keep left-to-right traversal before assembling the final ON expression.
            return SqlTable.Join(
                left = table(node.left),
                joinType = node.joinType,
                right = table(node.right),
                condition = if (cross) null else context.and(condition, deletion)?.let(SqlJoinCondition::On)
            )
        }

        /**
         * Materialize derived sources with the shared parameter namespace. For
         * physical sources keep the database and table as separate identifier
         * parts, even when a user supplied alias replaces the visible table.
         */
        private fun leafTable(leaf: FromSourceLeaf): SqlTable {
            leaf.query?.let { query ->
                return SqlTable.Subquery(
                    query = query.materializeSqlQuery(
                        parameters, parameterCounter, dataSource, parameterFields, planSlots
                    ),
                    alias = SqlTableAlias(requireNotNull(context.derivedAliasFor(leaf.pojo)))
                )
            }
            val table = context.metadataFor(leaf.pojo).tableName
            val database = context.databaseFor(leaf.pojo)
            return physicalTable(database, table, context.sourceAliasFor(leaf.pojo))
        }
    }

    private fun where(
        dataSource: KronosDataSourceWrapper,
        parameters: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>,
        crossJoinFilters: List<SqlExpr>
    ): SqlExpr? {
        var result = context.where
            ?.rewriteRuntimeQualifiers()
        if (result == null) {
            val rootValues = context.root.toDataMap()
            // Fold predicates in metadata order without building a list for an empty example row.
            for (field in context.allFields) {
                val value = rootValues[field.name] ?: continue
                val parameterName = uniqueParameterName(field.name, parameters)
                parameters[parameterName] = value
                parameterFields[parameterName] = field
                val predicate = field.toSqlParameterEq(parameterName, useTableAlias = true).rewriteRuntimeQualifiers()
                result = context.and(result, predicate)
            }
        }
        context.rootLogicDeleteStrategy?.execute(defaultValue = false) { field, _ ->
            result = context.and(result, logicDeleteExpression(context.state.current.rootLeaf(), dataSource, field))
        }
        crossJoinFilters.forEach { filter -> result = context.and(result, filter) }
        return context.and(result, cursorCondition(parameters, parameterFields))
    }

    private fun logicDeleteExpression(
        leaf: FromSourceLeaf,
        dataSource: KronosDataSourceWrapper,
        explicitField: Field? = null
    ): SqlExpr? {
        if (leaf.query != null) return null
        var expression: SqlExpr? = null
        val strategy = context.metadataFor(leaf.pojo).logicDeleteStrategy ?: return null
        strategy.execute(defaultValue = false) { field, _ ->
            val target = explicitField ?: field
            expression = SqlExpr.Binary(
                SqlExpr.Column(
                    tableName = context.qualifierFor(leaf.pojo),
                    columnName = target.columnName,
                    qualifier = SqlIdentifier.of(context.qualifierFor(leaf.pojo))
                ),
                SqlBinaryOperator.Equal,
                databaseBooleanLiteral(dataSource, target, false)
            )
        }
        return expression
    }

    /**
     * A column-to-column ON predicate cannot introduce a parameter collision.
     * Always apply the captured alias and derived-column rules, even in that case.
     * For value predicates, reserve names against earlier clauses before rewriting.
     */
    private fun bindJoinCondition(
        snapshot: JoinConditionSnapshot,
        parameters: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>,
        slotBindings: com.kotlinorm.beans.dsl.SqlSlotBindings
    ): SqlExpr {
        val scoped = slotBindings.importExpression(context.conditionExpression(snapshot), snapshot.compiledSqlSlots)
        if (snapshot.parameters.isEmpty()) return scoped.bindDerivedConditionColumns()
        val renames = linkedMapOf<String, String>()
        snapshot.parameters.forEach { (name, value) ->
            val uniqueName = uniqueParameterName(name, parameters)
            parameters[uniqueName] = value
            snapshot.parameterFields[name]?.let { parameterFields[uniqueName] = it }
            if (uniqueName != name) renames[name] = uniqueName
        }
        return scoped
            .renameNamedParameters(renames)
            .bindDerivedConditionColumns()
    }

    private fun orderItems(
        planSlots: com.kotlinorm.beans.dsl.SqlSlotBindings,
        selectItems: List<SqlSelectItem>,
        dataSource: KronosDataSourceWrapper,
        parameters: MutableMap<String, Any?>,
        parameterCounter: MutableMap<String, Int>,
        parameterFields: MutableMap<String, Field>
    ): List<SqlOrderingItem> {
        val items = context.orderByItems
        if (items.isEmpty()) return emptyList()
        // Scalar subqueries may mutate captured aliases. Only an uninterrupted run of
        // already-qualified field keys can share the same qualifier resolution.
        if (items.size > 1 && items.all { it is KTableForSort.SortItem.FieldItem && it.expr != null } &&
            context.runtimeQualifierReplacements().isEmpty()
        ) {
            return items.map { item ->
                orderingItem(requireNotNull((item as KTableForSort.SortItem.FieldItem).expr), item.ordering)
            }
        }
        return items.map { item ->
            orderingItem(
                expr = when (item) {
                    is KTableForSort.SortItem.FieldItem ->
                        item.expr?.rewriteRuntimeQualifiers()
                            ?: selectItems.orderAlias(item.field.name)
                            ?: item.field.toSyntaxExpr()
                    is KTableForSort.SortItem.ExpressionItem -> item.expression.rewriteRuntimeQualifiers()
                    is KTableForSort.SortItem.SelectableItem ->
                        SqlExpr.Subquery(
                            item.query.materializeSqlQuery(
                                parameters, parameterCounter, dataSource, parameterFields, planSlots
                            )
                        )
                },
                direction = item.ordering
            )
        }
    }

    private fun cursorCondition(
        parameters: MutableMap<String, Any?>,
        parameterFields: MutableMap<String, Field>
    ): SqlExpr? {
        val spec = context.cursorSpec ?: return null
        if (spec.cursor == null) return null
        val fields = context.orderByItems.map { item ->
            require(item is KTableForSort.SortItem.FieldItem) {
                "Cursor pagination requires field-based orderBy items."
            }
            item
        }
        val parts = fields.mapIndexed { index, item ->
            val key = context.cursorKey(item.field)
            require(spec.values.containsKey(key)) {
                "Cursor token is missing orderBy field '${item.field.name}'."
            }
            val value = spec.values[key]
                ?: error("Cursor token contains null for orderBy field '${item.field.name}', which is not supported.")
            val parameterName = uniqueParameterName(cursorParameterName(key), parameters)
            parameters[parameterName] = value
            parameterFields[parameterName] = item.field
            val comparison = SqlExpr.Binary(
                item.expr?.rewriteRuntimeQualifiers() ?: item.field.toSyntaxExpr(),
                if (item.ordering == SqlOrdering.Desc) SqlBinaryOperator.LessThan else SqlBinaryOperator.GreaterThan,
                SqlExpr.Parameter(SqlParameter.Named(parameterName))
            )
            fields.take(index).fold(comparison) { expression, previous ->
                val previousKey = context.cursorKey(previous.field)
                val previousValue = spec.values[previousKey]
                    ?: error("Cursor token contains null for orderBy field '${previous.field.name}', which is not supported.")
                val previousParameter = uniqueParameterName(cursorParameterName(previousKey), parameters)
                parameters[previousParameter] = previousValue
                parameterFields[previousParameter] = previous.field
                SqlExpr.Binary(
                    SqlExpr.Binary(
                        previous.expr?.rewriteRuntimeQualifiers() ?: previous.field.toSyntaxExpr(),
                        SqlBinaryOperator.Equal,
                        SqlExpr.Parameter(SqlParameter.Named(previousParameter))
                    ),
                    SqlBinaryOperator.And,
                    expression
                )
            }
        }
        return parts.drop(1).fold(parts.firstOrNull()) { left, right ->
            if (left == null) right else SqlExpr.Binary(left, SqlBinaryOperator.Or, right)
        }
    }

    private fun sqlServerPageOrderItems(
        dataSource: KronosDataSourceWrapper,
        limit: SqlLimit?
    ): List<SqlOrderingItem>? {
        if (dataSource === NoneDataSourceWrapper) return null
        if (dataSource.dbType != DBType.Mssql || limit?.offset == null || context.orderByItems.isNotEmpty()) return null
        val primaryKey = context.allFields.firstOrNull { it.primaryKey != PrimaryKeyType.NOT }
            ?: error("SQL Server page() requires orderBy() when no primary key is available for deterministic ordering.")
        return listOf(SqlOrderingItem(primaryKey.toSyntaxExpr()))
    }

    private fun Field.toSyntaxSelectItem(
        outputName: String? = null,
        exprOverride: SqlExpr? = null
    ): SqlSelectItem.Expr {
        val expr = exprOverride ?: toSyntaxExpr()
        val sourceExpr = expr as? SqlExpr.Column
        val sourceOutputName = name.ifBlank { columnName }
        val resolvedOutputName = outputName ?: sourceOutputName
        val alias = when {
            outputName != null -> outputName
            name != columnName -> name
            else -> null
        }
        return SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = resolvedOutputName,
                expression = expr,
                scope = if (alias == null) SqlSelectItemSourceScope.Source else SqlSelectItemSourceScope.Selected,
                source = SqlSelectItemSource(
                    tableName = sourceExpr?.tableName,
                    columnName = sourceExpr?.columnName ?: columnName,
                    qualifier = sourceExpr?.qualifier
                ),
                userReferenceable = true
            )
        )
    }

    private fun Field.toCursorSelectItem(alias: String): SqlSelectItem.Expr {
        val expr = toSyntaxExpr()
        return SqlSelectItem.Expr(
            expr = expr,
            alias = alias,
            metadata = SqlSelectItemAliasMetadata(
                outputName = alias,
                expression = expr,
                scope = SqlSelectItemSourceScope.Selected,
                userReferenceable = false
            )
        )
    }

    private fun Field.toSyntaxExpr(): SqlExpr.Column {
        val table = context.qualifierFor(tableName.ifBlank { context.tableName })
        return SqlExpr.Column(
            tableName = table.takeIf { it.isNotBlank() },
            columnName = columnName,
            qualifier = table.takeIf { it.isNotBlank() }?.let(context::qualifierIdentifierFor)
        )
    }

    private fun Field.toSyntaxExpr(source: KPojo): SqlExpr.Column {
        val table = context.qualifierFor(source)
        return SqlExpr.Column(
            tableName = table.takeIf { it.isNotBlank() },
            columnName = columnName,
            qualifier = table.takeIf { it.isNotBlank() }?.let(context::qualifierIdentifierFor)
        )
    }

    private fun SqlSelectItem.rewriteRuntimeQualifiers(): SqlSelectItem = when (this) {
        is SqlSelectItem.Asterisk -> {
            val replacement = tableName?.let(context.runtimeQualifierReplacements()::get)
            if (replacement == null) {
                this
            } else {
                copy(tableName = replacement, qualifier = context.qualifierIdentifierFor(replacement))
            }
        }
        is SqlSelectItem.Expr -> {
            val currentMetadata = metadata
            val rewrittenExpression = expr
                .rewriteRuntimeQualifiers()
                .let { expression ->
                    if (currentMetadata?.scope == SqlSelectItemSourceScope.Selected) {
                        expression
                    } else {
                        expression.bindDerivedConditionColumns()
                    }
                }
            copy(
                expr = rewrittenExpression,
                metadata = currentMetadata?.copy(
                    expression = rewrittenExpression,
                    source = currentMetadata.source?.let { source ->
                        val replacement = source.tableName?.let(context.runtimeQualifierReplacements()::get)
                        if (replacement == null) {
                            source
                        } else {
                            source.copy(
                                tableName = replacement,
                                qualifier = context.qualifierIdentifierFor(replacement)
                            )
                        }
                    }
                )
            )
        }
    }

    private fun SqlExpr.rewriteRuntimeQualifiers(): SqlExpr =
        rewriteJoinQualifiers(context.runtimeQualifierReplacements(), context::qualifierIdentifierFor)

    /**
     * Join predicates first capture physical column names and then resolve their aliases.
     * Bind derived columns to exported names at this level without entering a nested query.
     */
    private fun SqlExpr.bindDerivedConditionColumns(): SqlExpr {
        // Physical columns created by FIR already have a structured qualifier. Database
        // routing and derived sources still need the full boundary-aware rewriter.
        if (!context.needsDerivedBinding && this is SqlExpr.Column && hasSimpleIdentifiers()) return this
        return object : SqlNodeRewriter {
            override fun rewriteExpr(expr: SqlExpr): SqlExpr = when (expr) {
                is SqlExpr.Column -> {
                    val alias = expr.tableName ?: context.derivedAliasForUnqualifiedColumn(expr.columnName)
                    if (alias == null) expr else {
                        // Resolve the exported spelling once for both the label and identifier.
                        val qualifier = expr.qualifier ?: context.qualifierIdentifierFor(alias)
                        val column = context.derivedOutputName(alias, expr.columnName)
                        expr.copy(
                            tableName = alias,
                            qualifier = qualifier,
                            columnName = column,
                            identifier = SqlIdentifier.of(column)
                        )
                    }
                }
                is SqlExpr.Subquery,
                is SqlExpr.ExistsPredicate -> expr
                is SqlExpr.QuantifiedComparisonPredicate -> expr.copy(expr = rewriteExpr(expr.expr))
                is SqlExpr.In -> expr.copy(
                    expr = rewriteExpr(expr.expr),
                    `in` = when (val operand = expr.`in`) {
                        is SqlInRightOperand.Values -> operand.copy(items = operand.items.map(::rewriteExpr))
                        is SqlInRightOperand.Subquery -> operand
                    }
                )
                else -> super.rewriteExpr(expr)
            }
        }.rewriteExpr(this)
    }

    private fun List<SqlSelectItem>.orderAlias(outputName: String): SqlExpr? =
        asSequence()
            .mapNotNull { (it as? SqlSelectItem.Expr)?.metadata }
            .firstOrNull { it.outputName == outputName && it.userReferenceable && it.scope != SqlSelectItemSourceScope.Source }
            ?.let { SqlExpr.Column(columnName = outputName) }

    private fun uniqueParameterName(name: String, parameters: Map<String, Any?>): String {
        if (name !in parameters) return name
        val match = parameterSuffixRegex.matchEntire(name)
        val base = match?.groupValues?.get(1) ?: name
        var index = match?.groupValues?.get(2)?.toIntOrNull() ?: 0
        var candidate: String
        do {
            candidate = "$base@${++index}"
        } while (candidate in parameters)
        return candidate
    }

    private fun cursorParameterName(key: String): String =
        "cursor_${key.replace(nonParameterCharacter, "_")}"

    private companion object {
        @Volatile
        var recentColumns: List<SqlSelectItem>? = null

        val nonParameterCharacter = Regex("[^A-Za-z0-9_]")
        val parameterSuffixRegex = Regex("""^(.+)@(\d+)$""")
    }
}

internal fun SqlExpr.rewriteJoinQualifiers(
    replacements: Map<String, String>,
    qualifierIdentifier: (String) -> SqlIdentifier = { SqlIdentifier.of(it) }
): SqlExpr {
    if (replacements.isEmpty()) return this
    return object : SqlNodeRewriter {
        override fun rewriteExpr(expr: SqlExpr): SqlExpr = when (expr) {
            is SqlExpr.Column -> expr.tableName?.let(replacements::get)?.let { replacement ->
                expr.copy(tableName = replacement, qualifier = qualifierIdentifier(replacement))
            } ?: expr
            is SqlExpr.Subquery,
            is SqlExpr.ExistsPredicate -> expr
            is SqlExpr.QuantifiedComparisonPredicate -> expr.copy(expr = rewriteExpr(expr.expr))
            is SqlExpr.In -> expr.copy(
                expr = rewriteExpr(expr.expr),
                `in` = when (val operand = expr.`in`) {
                    is SqlInRightOperand.Values -> operand.copy(items = operand.items.map(::rewriteExpr))
                    is SqlInRightOperand.Subquery -> operand
                }
            )
            else -> super.rewriteExpr(expr)
        }
    }.rewriteExpr(this)
}
