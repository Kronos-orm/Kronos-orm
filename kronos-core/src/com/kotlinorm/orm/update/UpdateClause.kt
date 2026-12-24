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

package com.kotlinorm.orm.update

import com.kotlinorm.beans.dsl.Field
import com.kotlinorm.beans.dsl.KTableForSet.CompiledAssignment
import com.kotlinorm.syntax.statement.SqlDmlStatement
import com.kotlinorm.syntax.statement.SqlUpdateSetPair
import com.kotlinorm.beans.dsl.SqlSlotBindings
import com.kotlinorm.beans.dsl.KTableForReference.Companion.afterReference
import com.kotlinorm.beans.dsl.KTableForSelect.Companion.afterSelect
import com.kotlinorm.beans.dsl.KTableForSet.Companion.afterSet
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.beans.parser.NamedParameterUtils
import com.kotlinorm.beans.task.KronosActionTask
import com.kotlinorm.beans.task.KronosActionTask.Companion.toKronosActionTask
import com.kotlinorm.beans.task.KronosOperationResult
import com.kotlinorm.beans.task.KronosAtomicActionTask
import com.kotlinorm.beans.task.executeSingleAction
import com.kotlinorm.enums.KOperationType
import com.kotlinorm.exceptions.EmptyFieldsException
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosDataSourceWrapper
import com.kotlinorm.orm.cascade.CascadeUpdateClause
import com.kotlinorm.orm.sql.SqlQueryPlan
import com.kotlinorm.orm.sql.materializeSqlQuery
import com.kotlinorm.orm.statement.slotAssignment
import com.kotlinorm.orm.statement.assignment
import com.kotlinorm.orm.statement.namedAssignment
import com.kotlinorm.orm.statement.MutationSubqueries
import com.kotlinorm.orm.statement.mutationTarget
import com.kotlinorm.orm.statement.OrmContext
import com.kotlinorm.orm.statement.OrmDmlRenderer
import com.kotlinorm.orm.statement.ParameterSource
import com.kotlinorm.syntax.expr.SqlBinaryOperator
import com.kotlinorm.syntax.expr.SqlExpr
import com.kotlinorm.syntax.statement.SqlAssignmentTarget
import com.kotlinorm.types.ToFilter
import com.kotlinorm.types.ToReference
import com.kotlinorm.types.ToSelect
import com.kotlinorm.types.ToSet
import com.kotlinorm.utils.DataSourceUtil.orDefault
import com.kotlinorm.utils.resolveRuntimeMetadata
import com.kotlinorm.utils.toLinkedSet
import kotlin.jvm.JvmName
import kotlin.reflect.KType

class UpdateClause<T : KPojo> private constructor(
    pojo: T,
    private val targetType: KType,
    setUpdateFields: ToSelect<T, Any?>,
    private var explicitAssignments: Boolean
) {
    constructor(
        pojo: T,
        targetType: KType,
        setUpdateFields: ToSelect<T, Any?> = null
    ) : this(pojo, targetType, setUpdateFields, setUpdateFields != null)

    internal val context = pojo.resolveRuntimeMetadata().let { metadata ->
        OrmContext(
            pojo = pojo,
            kType = metadata.kType,
            tableName = metadata.tableName,
            declaredTableName = metadata.allColumns.firstOrNull { it.tableName.isNotBlank() }?.tableName
                ?: metadata.tableName,
            operationType = KOperationType.UPDATE,
            fields = metadata.allColumns,
            // Only an implicit SET needs a snapshot of every declaration. Keep the
            // original order and deduplication there, even with custom column metadata.
            allFields = if (explicitAssignments) emptyList() else metadata.allFields.toList(),
            fieldMap = metadata.fieldMap,
            createTimeStrategy = metadata.createTimeStrategy,
            updateTimeStrategy = metadata.updateTimeStrategy,
            logicDeleteStrategy = metadata.logicDeleteStrategy,
            optimisticLockStrategy = metadata.optimisticLockStrategy
        )
    }
    private var hasQueryAssignments = false
    // Keep each scope attached to its own SET pair until policies and patches have run.
    private var firstScope: AssignmentScope? = null
    private var additionalScopes: MutableMap<String, AssignmentScope>? = null

    /** Single-column UPDATE retains the FIR recorder binding directly until planning finishes. */
    private sealed class AssignmentScope(val pair: SqlUpdateSetPair) {
        val column = (pair.target as SqlAssignmentTarget.Column).identifier.canonical

        class Scalar(pair: SqlUpdateSetPair, val compiled: CompiledAssignment) : AssignmentScope(pair)
        class Query(
            pair: SqlUpdateSetPair,
            val plan: SqlQueryPlan,
            val source: ParameterSource
        ) : AssignmentScope(pair)
    }

    init {
        if (setUpdateFields != null) {
            context.pojo.afterSelect { selectTable ->
                setUpdateFields(selectTable)
                fields.forEach { field ->
                    val parameterName = "${field.name}New"
                    context.bind(parameterName, context.sourceValues[field.name], field, ParameterSource.Assignment)
                    context.addOrReplaceSetPair(field.namedAssignment(parameterName))
                }
            }
        }
    }

    /**
     * Capture an ordinary single assignment directly after the callback. Multiple
     * assignments still use a snapshot because materializing a nested query can
     * execute arbitrary user code. Arithmetic updates keep their original precedence.
     */
    fun set(newValue: ToSet<T, Unit>): UpdateClause<T> {
        explicitAssignments = true
        newValue ?: throw EmptyFieldsException()
        context.pojo.afterSet {
            newValue(it)
            singleCompiledAssignment?.let { assignment ->
                assignSlot(checkNotNull(assignment.binding.field), assignment)
                return@afterSet
            }
            if (fields.size == 1 && !hasArithmeticAssignments) {
                val field = fields.single()
                assignValue(field, fieldParamMap, compiledAssignment(field))
                return@afterSet
            }
            // Resolve arithmetic operations before executing any expression callbacks.
            val plusAssignMap = plusAssignFields.toMap()
            val minusAssignMap = minusAssignFields.toMap()
            fields.toList().forEach { field ->
                when {
                    plusAssignMap.containsKey(field) -> {
                        val parameterName = "${field.name}2PlusNew"
                        context.bind(parameterName, plusAssignMap[field], field, ParameterSource.Assignment)
                        context.addOrReplaceSetPair(field.assignment(parameterName, SqlBinaryOperator.Plus))
                    }

                    minusAssignMap.containsKey(field) -> {
                        val parameterName = "${field.name}2MinusNew"
                        context.bind(parameterName, minusAssignMap[field], field, ParameterSource.Assignment)
                        context.addOrReplaceSetPair(field.assignment(parameterName, SqlBinaryOperator.Minus))
                    }

                    else -> assignValue(field, fieldParamMap, compiledAssignment(field))
                }
            }
        }
        return this
    }

    /** Keep the same assignment identity for policy replacement and later cascade binding. */
    private fun assignSlot(field: Field, compiled: CompiledAssignment) {
        val pair = field.slotAssignment(compiled.parameter)
        context.addOrReplaceSetPair(pair)
        rememberScope(AssignmentScope.Scalar(pair, compiled))
    }

    /** Bind literal values only; a SQL expression or subquery supplies its own parameters. */
    private fun assignValue(field: Field, values: Map<Field, Any?>, compiled: CompiledAssignment?) {
        if (compiled != null && values[field] === compiled.binding.value) {
            return assignSlot(field, compiled)
        }
        val name = "${field.name}New"
        val value = values[field]
        assignExpression(field, value, name, ParameterSource.Assignment)
    }

    fun cascade(enabled: Boolean): UpdateClause<T> {
        context.cascadeEnabled = enabled
        return this
    }

    fun cascade(someFields: ToReference<T, Any?>): UpdateClause<T> {
        someFields ?: throw EmptyFieldsException()
        context.cascadeEnabled = true
        context.pojo.afterReference {
            someFields(it)
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }
            context.cascadeAllowed = fields.toSet()
        }
        return this
    }

    fun by(someFields: ToSelect<T, Any?>): UpdateClause<T> {
        someFields ?: throw EmptyFieldsException()
        context.pojo.afterSelect {
            someFields(it)
            if (fields.isEmpty()) {
                throw EmptyFieldsException()
            }
            context.bindKeys(fields)
        }
        return this
    }

    /**
     * Capture the supplied predicate before adding it to this update. Check the new capture
     * independently from any earlier by or where clause so a missing predicate cannot hide
     * behind fields that were already bound. A compiled condition may explicitly yield no SQL.
     */
    fun where(updateCondition: ToFilter<T, Boolean?>? = null): UpdateClause<T> {
        if (updateCondition != null) context.captureCondition(updateCondition)
        return this
    }

    /**
     * Recognize only raw predicates in the current WHERE scope. SQL string literals
     * and comments obey the normal parameter lexer. A nested SELECT has its own scope.
     */
    private fun SqlExpr.collectRawParameters(names: MutableSet<String>) {
        when (this) {
            is SqlExpr.UnsafeRaw -> names.addAll(NamedParameterUtils.parameterNames(sql).used)
            is SqlExpr.Binary -> {
                left.collectRawParameters(names)
                right.collectRawParameters(names)
            }
            is SqlExpr.Unary -> expr.collectRawParameters(names)
            else -> Unit
        }
    }

    /**
     * An explicit patch cannot trigger a full-row update. Resolve the entire input
     * before applying any changes so an unknown name cannot leave a partial patch.
     * Raw WHERE parameters take precedence over similarly named SET targets.
     */
    fun patch(vararg pairs: Pair<String, Any?>): UpdateClause<T> {
        explicitAssignments = true
        if (pairs.isEmpty()) throw EmptyFieldsException()
        val conditions = buildSet<String> { context.where?.collectRawParameters(this) }
        val fields = pairs.map { (name, _) ->
            val target = context.fields.firstOrNull { it.name == name || it.columnName == name }
            require(target != null || name in conditions) { "Unknown update field or parameter '$name'" }
            target
        }
        pairs.forEachIndexed { index, (name, value) ->
            val target = fields[index]
            if (name in conditions) {
                context.bind(name, value, target, ParameterSource.Condition)
            } else {
                val field = requireNotNull(target)
                assignExpression(field, value, "${field.name}New", ParameterSource.Patch)
            }
        }
        return this
    }

    /**
     * Capture the query at the assignment, exactly once. The caller can subsequently
     * mutate its builder. Only the captured plan participates in later UPDATE previews.
     * Defer collision handling because WHERE can still introduce names and slot ids.
     */
    private fun assignExpression(field: Field, value: Any?, parameterName: String, source: ParameterSource) {
        if (value !is KSelectable<*>) return context.assignValue(field, value, parameterName, source)
        val plan = value.toSqlQueryPlan()
        val expression = MutationSubqueries.expression(field.columnName, plan.query)
        val pair = SqlUpdateSetPair(field.mutationTarget(), expression)
        context.addOrReplaceSetPair(pair)
        if (plan.parameters.isEmpty() && plan.compiledSqlSlots == null) return
        rememberScope(AssignmentScope.Query(pair, plan, source))
        hasQueryAssignments = true
    }

    /** Import only surviving subqueries into this execution's reserved names and slots. */
    private fun materializeAssignment(
        scope: AssignmentScope.Query,
        slots: SqlSlotBindings,
        additions: MutableList<String>
    ): SqlExpr {
        val parameters = context.mutableParameterValues()
        val fields = linkedMapOf<String, Field>()
        val query = scope.plan.materializeSqlQuery(
            parameters, parameterFields = fields, slotBindings = slots
        )
        // The builder may be previewed again with another dialect or different bindings.
        // Record only the nested additions for removal after this task has captured them.
        for ((name, value) in parameters) {
            if (name in context.parameterBindings) continue
            additions += name
            context.bind(name, value, fields[name], scope.source)
        }
        return if (query === scope.plan.query) scope.pair.value else MutationSubqueries.expression(scope.column, query)
    }

    /** The latest binding wins even when the same call site returns the very same pair. */
    private fun rememberScope(scope: AssignmentScope) {
        if (firstScope == null || firstScope?.column == scope.column) {
            firstScope = scope
            return
        }
        val more = additionalScopes ?: mutableMapOf<String, AssignmentScope>().also { additionalScopes = it }
        more[scope.column] = scope
    }

    /** A patch or policy may have replaced the original pair with an ordinary assignment. */
    private fun scopeOf(pair: SqlUpdateSetPair): AssignmentScope? {
        val first = firstScope ?: return null
        if (first.pair === pair) return first
        val more = additionalScopes ?: return null
        val target = pair.target as? SqlAssignmentTarget.Column ?: return null
        return more[target.identifier.canonical]?.takeIf { it.pair === pair }
    }

    /**
     * Import only surviving assignments. A strategy can remove or replace a SET target.
     * A fresh destination on each build also prevents a second preview accumulating values.
     * Reserve WHERE first so the cascade can reuse its original expression and slot names.
     */
    private fun bindAssignments(
        statement: SqlDmlStatement.Update,
        slots: SqlSlotBindings,
        additions: MutableList<String>?
    ): SqlDmlStatement.Update {
        if (firstScope == null) return statement
        // A single captured SET can reuse the original statement unless its id collides.
        val scalar = firstScope as? AssignmentScope.Scalar
        if (scalar != null && statement.setPairs.singleOrNull() === scalar.pair) {
            val expression = scalar.compiled.attach(slots)
            if (expression === scalar.pair.value) return statement
            return statement.copy(setPairs = listOf(scalar.pair.copy(value = expression)))
        }
        var rewritten: MutableList<SqlUpdateSetPair>? = null
        for ((index, pair) in statement.setPairs.withIndex()) {
            val scope = scopeOf(pair) ?: continue
            val expression = when (scope) {
                is AssignmentScope.Scalar -> scope.compiled.attach(slots)
                is AssignmentScope.Query -> materializeAssignment(scope, slots, checkNotNull(additions))
            }
            if (expression === pair.value) continue
            // A shared predicate call site can also appear in a SET subquery.
            val pairs = rewritten ?: statement.setPairs.toMutableList().also { rewritten = it }
            pairs[index] = pair.copy(value = expression)
        }
        return rewritten?.let { statement.copy(setPairs = it) } ?: statement
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("buildInContext")
    fun build(): KronosActionTask = build(wrapper)

    /**
     * Apply column strategies before rendering. When cascade loading is disabled,
     * skip resolving every SET target back to its mapped field. The normal task
     * wrapper retains transaction, event and JDBC null-binding behavior.
     */
    fun build(wrapper: KronosDataSourceWrapper? = null): KronosActionTask =
        withUpdateTask(wrapper.orDefault(), single = { it.toKronosActionTask() }, action = { it })

    /**
     * Direct execution skips the mutable action facade for a single non-cascading task.
     * Cascades still receive the final strategy-adjusted targets and their raw values.
     */
    private inline fun <R> withUpdateTask(
        dataSource: KronosDataSourceWrapper,
        single: (KronosAtomicActionTask) -> R,
        action: (KronosActionTask) -> R
    ): R {
        // Both build and execute must reject an empty explicit SET before the planner
        // can synthesize default assignments. Copy WHERE slots only for a nested SET.
        if (explicitAssignments && context.setPairs.isEmpty()) throw EmptyFieldsException()
        val slots = if (firstScope == null) context.compiledSqlSlots else context.compiledSqlSlots.detachedCopy()
        // Keep the strategy-adjusted pair identities for cascades. Slot collision handling
        // may rewrite the parent SQL without changing the child's original binding source.
        val planned = UpdatePlanner.plan(context, dataSource)
        val additions = if (hasQueryAssignments) mutableListOf<String>() else null
        val rootTask: KronosAtomicActionTask
        val cascadeTask: KronosActionTask?
        try {
            val statement = bindAssignments(planned, slots, additions)
            rootTask = OrmDmlRenderer.render(context, dataSource, statement, slots)
            // Custom Field subclasses may observe columnName reads during target resolution.
            cascadeTask = if (!context.cascadeEnabled && context.fields.all { it::class == Field::class }) {
                null
            } else buildCascade(planned, rootTask)
        } finally {
            // Restore the reusable clause even if planning or codec conversion fails.
            additions?.forEach { context.parameterBindings.remove(it) }
        }
        return if (cascadeTask == null) single(rootTask) else action(cascadeTask)
    }

    /** Cascades bind raw values from the pre-renumbering assignment pairs. */
    private fun buildCascade(planned: SqlDmlStatement.Update, rootTask: KronosAtomicActionTask): KronosActionTask {
        // The cascade needs the physical target after strategy additions and removals.
        val toUpdateFields = planned.setPairs.mapNotNull { pair ->
            val column = (pair.target as? SqlAssignmentTarget.Column)?.identifier?.last ?: return@mapNotNull null
            context.fields.find { it.columnName == column }
        }.toLinkedSet()
        return CascadeUpdateClause.build(
            context.cascadeEnabled,
            context.cascadeAllowed,
            context.pojo,
            targetType,
            cascadeParameters(planned),
            toUpdateFields,
            planned.where,
            rootTask,
            context.compiledSqlSlots.takeUnless { it.isEmpty }?.detachedCopy()
        )
    }

    /** Child updates bind raw values through their own target field codecs. */
    private fun cascadeParameters(statement: SqlDmlStatement.Update): Map<String, Any?> {
        if (firstScope == null) return context.parameterValues()
        val result = context.mutableParameterValues()
        for (pair in statement.setPairs) {
            val scope = scopeOf(pair) as? AssignmentScope.Scalar ?: continue
            val binding = scope.compiled.binding
            val field = binding.field ?: continue
            result["${field.name}New"] = binding.value
        }
        return result
    }

    context(wrapper: KronosDataSourceWrapper)
    @JvmName("executeInContext")
    fun execute(): KronosOperationResult = execute(wrapper)

    fun execute(wrapper: KronosDataSourceWrapper? = null): KronosOperationResult {
        // Resolve a tenant once for SQL planning, transaction creation and cascade hooks.
        val dataSource = wrapper.orDefault()
        return withUpdateTask(dataSource, single = { it.executeSingleAction(dataSource) }, action = { it.execute(dataSource) })
    }

    internal companion object {
        /** A filtered write always supplies SET, so it can never request an implicit full-row update. */
        fun <T : KPojo> forExplicitSet(pojo: T, type: KType): UpdateClause<T> =
            UpdateClause(pojo, type, null, explicitAssignments = true)
    }
}
